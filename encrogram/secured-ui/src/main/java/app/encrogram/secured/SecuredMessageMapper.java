package app.encrogram.secured;

import android.content.Context;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.URLSpan;
import android.text.util.Linkify;

import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.TextStyleSpan;
import org.telegram.ui.Components.URLSpanBrowser;
import org.telegram.ui.Components.URLSpanMono;
import org.telegram.ui.Components.URLSpanReplacement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;

import app.encrogram.core.api.ChatKind;
import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.GroupEvent;
import app.encrogram.core.api.MemberRole;
import app.encrogram.core.api.MessageSender;
import app.encrogram.core.api.MessageStatus;
import app.encrogram.core.api.QuotePreview;
import app.encrogram.core.api.ReactionCount;
import app.encrogram.core.api.ReportReason;
import app.encrogram.core.api.SecuredMessage;
import app.encrogram.core.api.TextSpan;
import app.encrogram.core.api.TextStyle;

/**
 * The ONLY place where a Telegram {@link MessageObject} is built from Secured data (AGENTS.md rule 1,
 * research/android-ui-reuse.md section 3.3). Reuse level 2: Telegram's model, restricted by this mapper.
 * <p>
 * The produced object is a local, never-serialised {@code TL_message} with a fixed text-only shape:
 * <ul>
 * <li>{@code media} is always {@code TL_messageMediaEmpty}; no webpage, document, photo or dice;</li>
 * <li>no reactions, fwd_from, reply_to header, reply markup, views, replies, via-bot, effect, ttl, grouped id,
 * rich message or summary fields (Telegram's reaction layout loads icons from its CDN, fwd_from triggers user
 * lookups, views queue a network request);</li>
 * <li>entities are only {@code TL_messageEntityUrl} (found locally with Android's Linkify, or a link the core's
 * markdown parse found), {@code TL_messageEntityTextUrl} (a titled link, http or https only), {@code TL_messageEntityItalic}
 * (our own "Forwarded", "Message deleted", report and blocked-member labels), {@code TL_messageEntityBold} (group mentions
 * the engine reported for the message, {@link MentionText}), and the core's own formatting as bold, italic, strike,
 * inline code and spoiler ({@link SecuredTextEntities}). Never custom emoji, Telegram mention, hashtag, bot command or
 * code block ({@code pre}, whose copy button skips our clipboard) entities: a mention is bold text, nothing to tap;</li>
 * <li>peer, sender and dialog id are the sentinel {@link #SENTINEL_ID};</li>
 * <li>the subclass {@link SecuredMessageObject} switches off the big animated emoji sticker lookup, the
 * emoji-to-Lottie replacement, avatars and the share button, and removes Telegram's own link spans (mention,
 * hashtag, cashtag, bot command, ...) every time Telegram parses the text ({@link LinkSpans});</li>
 * <li>{@code out}, {@code id} sign, {@code send_state} and {@code unread} follow our honest status mapping:
 * clock while sending, one tick on our server, two ticks when delivered (no "read" state exists), error when
 * failed.</li>
 * </ul>
 * The Secured message id (a long) never becomes a Telegram id: each chat screen numbers its messages with a local
 * counter ({@link #localId(long)}).
 */
public final class SecuredMessageMapper {

    /**
     * Peer, sender and dialog id of every Secured MessageObject. Why this value is safe:
     * <ul>
     * <li>it is about 2.2e18, far above 2^52. Telegram user ids are positive and below 2^40 (Telegram's API rules
     * allow at most 52 significant bits for any peer id), so no Telegram account, bot or service user can ever
     * have it, and {@code MessagesController.getUser(id)} (a plain in-memory map lookup) returns null: the cell
     * finds no name, avatar, premium badge or profile to show (leak catalogue item 5, "wrong identity");</li>
     * <li>bits 61, 62 and 63 are clear, so {@code DialogObject} reads it as an ordinary user dialog: not a folder
     * (bit 61), not a secret chat (bit 62, which would look up an encrypted chat and the current user) and not a
     * group or channel (negative);</li>
     * <li>it is not 0: {@code MessagesController.getUser(0)} returns the logged-in Telegram user;</li>
     * <li>it differs from every special id in {@code UserObject} (777000, REPLY_BOT, VERIFY, ANONYMOUS, OAUTH) and
     * from {@code UserConfig.clientUserId} (below 2^40), so Saved Messages, "replies" and service-notification
     * code paths never trigger, and {@code MediaController.isPlayingMessage} can never match a Telegram
     * message.</li>
     * </ul>
     */
    public static final long SENTINEL_ID = 0x1EC0_0000_0000_0001L;

    private final int account;
    private final String deletedText;
    private final String blockedText;
    private final String forwardedLabel;
    private final String quoteFallback;
    private final String emptyText;
    private final String youName;
    private final Context context;

    /** Groups: resolves the sender name of a quoted message (null = unknown). Set by the chat screen. */
    public interface SenderLookup {
        String nameOf(long securedMessageId);
    }

    private ChatKind kind = ChatKind.DIRECT;
    private SenderLookup senderLookup;
    private Theme.ResourcesProvider avatarResources;

    private String peerName = "";
    private String selfName;

    private final HashMap<Long, Integer> localIds = new HashMap<>();
    private int nextLocalId = 1;

    public SecuredMessageMapper(Context context, int account) {
        this.account = account;
        this.context = context;
        this.deletedText = context.getString(R.string.secchat_deleted);
        this.blockedText = context.getString(R.string.secfmt_blocked);
        this.forwardedLabel = context.getString(R.string.secchat_forwarded);
        this.quoteFallback = context.getString(R.string.secchat_quote_fallback);
        this.emptyText = context.getString(R.string.secchat_empty_message);
        this.youName = context.getString(R.string.secchat_you);
        this.selfName = youName;
    }

    /** Display names used for reply headers and {@code customName}. Both are Secured names, never Telegram's. */
    public void setNames(String peerName, String selfName) {
        this.peerName = peerName != null ? peerName : "";
        this.selfName = selfName != null && !selfName.isEmpty() ? selfName : youName;
    }

    /** GROUP and CHANNEL chats get sender names, colours and avatars on incoming bubbles. */
    public void setKind(ChatKind kind) {
        this.kind = kind != null ? kind : ChatKind.DIRECT;
    }

    public void setSenderLookup(SenderLookup lookup) {
        this.senderLookup = lookup;
    }

    public void setAvatarResources(Theme.ResourcesProvider provider) {
        this.avatarResources = provider;
    }

    private boolean isGroup() {
        return kind != ChatKind.DIRECT;
    }

    public String peerName() {
        return peerName;
    }

    public String selfName() {
        return selfName;
    }

    /** A small positive id for a Secured message, stable for the life of this mapper (one chat screen). */
    public int localId(long securedMessageId) {
        Integer id = localIds.get(securedMessageId);
        if (id == null) {
            id = nextLocalId;
            nextLocalId = nextLocalId >= Integer.MAX_VALUE - 1 ? 1 : nextLocalId + 1;
            localIds.put(securedMessageId, id);
        }
        return id;
    }

    /**
     * A collapsed row: a deleted message, or a blocked member's. It shows only our label, and the chat screen offers
     * nothing that would use its content: no reply (menu, swipe or selection bar), forward, copy, reaction, edit or
     * details. The one predicate for both the bubble and those actions.
     */
    static boolean isCollapsed(SecuredMessage m) {
        return m.getDeleted() || m.getBlockedSender();
    }

    // ---- mapping ----------------------------------------------------------------------------------------------

    /** Builds the text-only MessageObject for one Secured message. Main thread only. */
    public MessageObject map(SecuredMessage m) {
        final boolean out = m.getOutgoing();
        final TLRPC.TL_message msg = baseMessage(out, (int) (m.getTimeMs() / 1000L));
        final ArrayList<TLRPC.MessageEntity> entities = new ArrayList<>();
        // A collapsed row: only our label, in italics. Never the old text, its formatting, links, quote or "Forwarded"
        // label, not even if the engine still sent them.
        final boolean collapsed = isCollapsed(m);
        final String body;
        if (collapsed) {
            body = m.getBlockedSender() ? blockedText : deletedText;
            entities.add(italic(0, body.length()));
        } else {
            body = body(m, entities);
        }
        msg.message = body;
        msg.entities = entities;
        if (!entities.isEmpty()) {
            msg.flags |= TLRPC.MESSAGE_FLAG_HAS_ENTITIES;
        }
        if (m.getEdited() && !collapsed) {
            msg.flags |= TLRPC.MESSAGE_FLAG_EDITED;
            msg.edit_date = msg.date; // the contract has no edit time; show the message time
        }
        applyStatus(msg, m);

        MessageObject reply = null;
        final QuotePreview quote = m.getReplyTo();
        if (quote != null && !collapsed) {
            reply = mapQuote(quote);
        }
        final SecuredMessageObject mo = new SecuredMessageObject(account, msg, reply, true);
        final MessageSender sender = m.getSender();
        if (isGroup() && !out && sender != null) {
            // Group bubble (research/group-ui-reuse.md section 1): Telegram's own name, colour and avatar fields,
            // fed from the member key. The sentinel stays the only peer id; no Telegram user object exists.
            mo.customName = sender.getDisplayName();
            mo.overrideLinkColor = AvatarDrawable.getColorIndex(Kit.colorKey(sender.getDisplayName()));
            final AvatarDrawable avatar = avatarResources != null ? new AvatarDrawable(avatarResources) : new AvatarDrawable();
            Kit.setAvatar(avatar, sender.getMemberId(), sender.getDisplayName());
            final android.graphics.drawable.Drawable photo = AvatarPhotos.drawable(sender.getAvatar());
            mo.customAvatarDrawable = photo != null ? photo : avatar;
            // The text width was measured at construction, before the avatar existed: measure again with the avatar column.
            mo.generateLayout(null);
        } else {
            mo.customName = out ? selfName : isGroup() ? "" : peerName;
        }
        if (reply != null) {
            mo.customReplyName = quote.getOutgoing() ? selfName : quoteAuthor(quote);
        }
        return mo;
    }

    /**
     * The shown text of a message that is not collapsed, and its entities: our italic "Forwarded" and report label lines,
     * then the text. Unformatted text gets Linkify web links and bold mentions, exactly as before P9; formatted text
     * gets the core's styles and links ({@link SecuredTextEntities}), with Linkify and mentions only outside them.
     * Captions come here too (the chat screen maps a caption as a text message), so the bubble, the media cell and the
     * viewer all show this one result.
     * <p>
     * Secrets fail closed: past {@link SecuredTextEntities#MAX_ENTITIES_WITH_SECRETS} entities Telegram might not draw a
     * secret's spoiler, so its characters are masked in the text itself and the spoiler entities dropped.
     */
    private String body(SecuredMessage m, ArrayList<TLRPC.MessageEntity> entities) {
        final FormattedText formatted = m.getFormatted();
        final String text = formatted != null ? formatted.getText() : m.getText();
        final boolean empty = text == null || text.isEmpty();
        final StringBuilder sb = new StringBuilder();
        if (m.getForwarded()) {
            entities.add(italic(0, forwardedLabel.length()));
            sb.append(forwardedLabel).append('\n');
        }
        final ReportReason report = m.getReport();
        if (report != null) {
            // A member's report, shown to moderators: the quote is the reported message, the text the reporter's comment.
            final String label = reportLabel(context, report);
            entities.add(italic(sb.length(), label.length()));
            sb.append(label);
            if (empty) return sb.toString();
            sb.append('\n');
        }
        final int from = sb.length();
        if (empty) {
            sb.append(emptyText);
            entities.add(italic(from, emptyText.length()));
            return sb.toString();
        }
        sb.append(text);
        final String body = sb.toString();
        if (formatted == null) {
            addUrlEntities(body, from, entities);
            addMentionEntities(body, from, m.getMentions(), entities);
            return body;
        }
        final List<SecuredTextEntities.Run> runs = SecuredTextEntities.plan(formatted, from);
        addFormatEntities(body, from, runs, entities);
        addMentionEntities(body, from, m.getMentions(), entities);
        if (!SecuredTextEntities.secretsOverBudget(runs, entities.size())) return body;
        for (int i = entities.size() - 1; i >= 0; i--) {
            if (entities.get(i) instanceof TLRPC.TL_messageEntitySpoiler) entities.remove(i);
        }
        return SecuredTextEntities.maskSecrets(body, runs);
    }

    /** "Reported: Spam" and so on: the label line of a report row. Also usable by other Secured screens. */
    static String reportLabel(Context context, ReportReason reason) {
        final int name;
        switch (reason) {
            case SPAM:
                name = R.string.secfmt_reason_spam;
                break;
            case ILLEGAL_CONTENT:
                name = R.string.secfmt_reason_content;
                break;
            case COMMUNITY_RULES:
                name = R.string.secfmt_reason_community;
                break;
            case PROFILE:
                name = R.string.secfmt_reason_profile;
                break;
            default:
                name = R.string.secfmt_reason_other;
                break;
        }
        return context.getString(R.string.secfmt_reported, context.getString(name));
    }

    private String quoteAuthor(QuotePreview quote) {
        if (isGroup()) {
            final Long qid = quote.getMessageId();
            final String who = qid != null && senderLookup != null ? senderLookup.nameOf(qid) : null;
            return who != null && !who.isEmpty() ? who : quoteFallback;
        }
        return peerName;
    }

    /** The quoted message of a reply, also text-only. Layout is generated by the cell, not here. */
    private MessageObject mapQuote(QuotePreview quote) {
        final TLRPC.TL_message msg = baseMessage(quote.getOutgoing(), 0);
        final Long qid = quote.getMessageId();
        msg.id = qid != null ? localId(qid) : 0;
        msg.message = quoteLine(context, quote);
        msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
        return new SecuredMessageObject(account, msg, null, false);
    }

    /**
     * The one line a quote shows, in a text bubble's reply header and a media bubble's ({@code SecuredMediaCell}): a
     * blocked member's message reads as their collapsed row does ("Message from a blocked member", never their text),
     * otherwise the text, or "Photo", "Video"... for media without a caption, or "Message".
     */
    static String quoteLine(Context context, QuotePreview quote) {
        if (quote.getBlockedSender()) return context.getString(R.string.secfmt_blocked);
        final String text = quote.getText();
        if (text != null && !text.isEmpty()) return text;
        return quote.getMediaKind() != null ? MediaText.kind(context, quote.getMediaKind()) : context.getString(R.string.secchat_quote_fallback);
    }

    private static TLRPC.TL_message baseMessage(boolean out, int date) {
        final TLRPC.TL_message msg = new TLRPC.TL_message();
        msg.out = out;
        msg.date = date;
        msg.dialog_id = SENTINEL_ID;
        msg.peer_id = new TLRPC.TL_peerUser();
        msg.peer_id.user_id = SENTINEL_ID;
        msg.from_id = new TLRPC.TL_peerUser();
        msg.from_id.user_id = SENTINEL_ID;
        msg.media = new TLRPC.TL_messageMediaEmpty();
        msg.flags = TLRPC.MESSAGE_FLAG_HAS_FROM_ID;
        msg.unread = false;
        return msg;
    }

    /** True when both messages draw the same bubble apart from the delivery status (reactions, canEdit, history, unread are not drawn by it). */
    public static boolean sameBubble(SecuredMessage a, SecuredMessage b) {
        return a == b || (a.getMessageId() == b.getMessageId() && a.getChatId() == b.getChatId()
                && a.getOutgoing() == b.getOutgoing() && a.getTimeMs() == b.getTimeMs()
                && a.getEdited() == b.getEdited() && a.getDeleted() == b.getDeleted()
                && a.getForwarded() == b.getForwarded() && a.getMentionsMe() == b.getMentionsMe()
                && java.util.Objects.equals(a.getText(), b.getText())
                && java.util.Objects.equals(a.getReplyTo(), b.getReplyTo())
                && java.util.Objects.equals(a.getExpiresAtMs(), b.getExpiresAtMs())
                && java.util.Objects.equals(a.getSender(), b.getSender())
                && java.util.Objects.equals(a.getEvent(), b.getEvent())
                && java.util.Objects.equals(a.getMedia(), b.getMedia())
                && java.util.Objects.equals(a.getMentions(), b.getMentions())
                && a.getBlockedSender() == b.getBlockedSender() && a.getReport() == b.getReport()
                && java.util.Objects.equals(a.getFormatted(), b.getFormatted()));
    }

    /** A status-only change: patches the send state of an already mapped object, with no new layout. Main thread only. */
    public void applyStatus(MessageObject mo, SecuredMessage m) {
        if (mo.messageOwner instanceof TLRPC.TL_message) applyStatus((TLRPC.TL_message) mo.messageOwner, m);
    }

    /** Honest status: see the class comment. The cell draws ticks only from these four fields. */
    private void applyStatus(TLRPC.TL_message msg, SecuredMessage m) {
        final int lid = localId(m.getMessageId());
        if (!m.getOutgoing()) {
            msg.id = lid;
            msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            msg.unread = false;
            return;
        }
        final MessageStatus status = m.getStatus();
        if (status == MessageStatus.SENDING) {
            msg.id = -lid;
            msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENDING;
            msg.unread = true;
        } else if (status == MessageStatus.FAILED) {
            msg.id = -lid;
            msg.send_state = MessageObject.MESSAGE_SEND_STATE_SEND_ERROR;
            msg.unread = true;
        } else if (status == MessageStatus.DELIVERED) {
            msg.id = lid;
            msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            msg.unread = false; // two ticks = delivered (Secured has no read receipts)
        } else {
            // SENT_TO_SERVER, or anything we do not know for an outgoing message: claim no more than one tick.
            msg.id = lid;
            msg.send_state = MessageObject.MESSAGE_SEND_STATE_SENT;
            msg.unread = true;
        }
    }

    /** Group mentions (RD2): bold, never Telegram's mention entity, and never over a link. */
    private static void addMentionEntities(String body, int from, java.util.Map<String, Long> mentions, ArrayList<TLRPC.MessageEntity> out) {
        if (mentions == null || mentions.isEmpty()) return;
        final int urls = out.size();
        for (int[] r : MentionText.ranges(body, from, mentions.keySet())) {
            boolean overlaps = false;
            for (int i = 0; i < urls; i++) {
                final TLRPC.MessageEntity e = out.get(i);
                if (r[0] < e.offset + e.length && e.offset < r[1]) {
                    overlaps = true;
                    break;
                }
            }
            if (overlaps) continue;
            final TLRPC.TL_messageEntityBold b = new TLRPC.TL_messageEntityBold();
            b.offset = r[0];
            b.length = r[1] - r[0];
            out.add(b);
        }
        java.util.Collections.sort(out, (a, b) -> Integer.compare(a.offset, b.offset));
    }

    private static TLRPC.TL_messageEntityItalic italic(int offset, int length) {
        final TLRPC.TL_messageEntityItalic e = new TLRPC.TL_messageEntityItalic();
        e.offset = offset;
        e.length = length;
        return e;
    }

    /**
     * The core's formatting (P9): each planned run becomes Telegram's entity for it. Web addresses the parse left as plain
     * text (a bare domain) still get Linkify's link, as unformatted text does, but never inside a formatted range.
     */
    private static void addFormatEntities(String body, int from, List<SecuredTextEntities.Run> runs, ArrayList<TLRPC.MessageEntity> out) {
        for (SecuredTextEntities.Run r : runs) {
            final TLRPC.MessageEntity e = entity(r);
            if (e != null) out.add(e);
        }
        addUrlEntities(body, from, out, runs);
        Collections.sort(out, (a, b) -> Integer.compare(a.offset, b.offset));
    }

    /** Telegram's entity for a run. CODE is inline code only, never {@code pre}; TEXT_URL carries the checked web address. */
    private static TLRPC.MessageEntity entity(SecuredTextEntities.Run r) {
        final TLRPC.MessageEntity e;
        switch (r.kind) {
            case BOLD:
                e = new TLRPC.TL_messageEntityBold();
                break;
            case ITALIC:
                e = new TLRPC.TL_messageEntityItalic();
                break;
            case STRIKE:
                e = new TLRPC.TL_messageEntityStrike();
                break;
            case CODE:
                e = new TLRPC.TL_messageEntityCode();
                break;
            case SECRET:
                e = new TLRPC.TL_messageEntitySpoiler();
                break;
            case URL:
                e = new TLRPC.TL_messageEntityUrl();
                break;
            case TEXT_URL:
                e = new TLRPC.TL_messageEntityTextUrl();
                e.url = r.url;
                break;
            default:
                return null;
        }
        e.offset = r.start;
        e.length = r.end - r.start;
        return e;
    }

    /**
     * Plain URLs only, found on the device by Android's Linkify. No mentions, hashtags, commands or emails, and no address
     * {@link SecuredWebUrl} refuses (user info before the host, say): it stays plain text.
     */
    private static void addUrlEntities(String body, int from, ArrayList<TLRPC.MessageEntity> out) {
        addUrlEntities(body, from, out, Collections.emptyList());
    }

    /** As above, skipping any address that overlaps one of {@code skip} (the core's formatted ranges). */
    private static void addUrlEntities(String body, int from, ArrayList<TLRPC.MessageEntity> out, List<SecuredTextEntities.Run> skip) {
        try {
            final SpannableString s = new SpannableString(body);
            if (!Linkify.addLinks(s, Linkify.WEB_URLS)) {
                return;
            }
            for (URLSpan span : s.getSpans(0, s.length(), URLSpan.class)) {
                final int start = s.getSpanStart(span);
                final int end = s.getSpanEnd(span);
                if (start < from || end <= start || SecuredTextEntities.covered(start, end, skip)) continue;
                // Telegram opens the shown text, with "http://" in front when it has no scheme (MessageObject.addEntitiesToText).
                final String shown = body.substring(start, end);
                if (!SecuredWebUrl.isSafe(shown.toLowerCase(java.util.Locale.ROOT).contains("://") ? shown : "http://" + shown)) continue;
                final TLRPC.TL_messageEntityUrl e = new TLRPC.TL_messageEntityUrl();
                e.offset = start;
                e.length = end - start;
                out.add(e);
            }
        } catch (Throwable ignore) {
            // Fail closed: no link spans at all.
        }
    }

    // ---- service rows -----------------------------------------------------------------------------------------

    /** Our own wording for a group service row ("X joined"). Plain text; shown through ChatActionCell.setCustomText. */
    public String eventText(GroupEvent e) {
        return eventText(context, kind, e);
    }

    /** The same wording for the chat list's preview when the newest item is a service row. */
    static String eventText(Context context, ChatKind kind, GroupEvent e) {
        final boolean channel = kind == ChatKind.CHANNEL;
        final String who = e.getMemberName();
        final String group = e.getGroupName();
        final boolean grouped = group != null && !group.isEmpty();
        final boolean named = who != null && !who.isEmpty();
        switch (e.getKind()) {
            case CREATED:
                return context.getString(channel ? R.string.secgroup_event_created_channel : R.string.secgroup_event_created_group);
            case INVITED:
                if (grouped) {
                    return named ? context.getString(R.string.secgroup_event_invited_to, who, group) : context.getString(R.string.secgroup_event_invited_you_to, group);
                }
                return named ? context.getString(R.string.secgroup_event_invited, who) : context.getString(R.string.secgroup_event_invited_you);
            case JOINED:
                return named ? context.getString(R.string.secgroup_event_joined, who) : context.getString(R.string.secgroup_event_joined_you);
            case JOINED_BY_LINK:
                return named ? context.getString(R.string.secgroup_event_joined_via_link, who) : context.getString(R.string.secgroup_event_joined_via_link_you);
            case LEFT:
                return named ? context.getString(R.string.secgroup_event_left, who) : context.getString(R.string.secgroup_event_left_you);
            case REMOVED:
                return named ? context.getString(R.string.secgroup_event_removed, who) : context.getString(R.string.secgroup_event_removed_unknown);
            case YOU_REMOVED:
                return context.getString(channel ? R.string.secgroup_event_you_removed_channel : R.string.secgroup_event_you_removed_group);
            case ROLE_CHANGED: {
                final String role = roleWithArticle(context, e.getRole());
                return named ? context.getString(R.string.secgroup_event_role, who, role) : context.getString(R.string.secgroup_event_role_you, role);
            }
            case GROUP_DELETED:
                return context.getString(channel ? R.string.secgroup_event_deleted_channel : R.string.secgroup_event_deleted_group);
            case GROUP_UPDATED:
                return context.getString(channel ? R.string.secgroup_event_updated_channel : R.string.secgroup_event_updated_group);
            case DELETED_BY_ADMIN:
                return context.getString(R.string.secgroup_event_deleted_by_admin);
            default:
                return "";
        }
    }

    private static String roleWithArticle(Context context, MemberRole role) {
        if (role == null) return context.getString(R.string.secgroup_role_member_a);
        switch (role) {
            case OWNER:
                return context.getString(R.string.secgroup_role_owner_a);
            case ADMIN:
                return context.getString(R.string.secgroup_role_admin_a);
            case MODERATOR:
                return context.getString(R.string.secgroup_role_moderator_a);
            case OBSERVER:
                return context.getString(R.string.secgroup_role_observer_a);
            default:
                return context.getString(R.string.secgroup_role_member_a);
        }
    }

    // ---- the restricted MessageObject -------------------------------------------------------------------------

    /**
     * Telegram's MessageObject with every automatic Telegram lookup this shape could reach switched off.
     * Overrides read only {@code messageOwner}: they also run inside MessageObject's constructor, before this
     * class's own fields would be set.
     */
    public static final class SecuredMessageObject extends MessageObject {

        SecuredMessageObject(int account, TLRPC.Message message, MessageObject reply, boolean generateLayout) {
            super(account, message, reply, generateLayout, false);
        }

        /** Single emoji stay big text: no MediaDataController.getEmojiAnimatedSticker, no sticker download. */
        @Override
        protected void checkBigAnimatedEmoji() {
            emojiAnimatedSticker = null;
            emojiAnimatedStickerId = null;
            generateLayout(null);
        }

        /** Two or three emoji stay local emoji bitmaps: no Telegram animated-emoji documents. */
        @Override
        public void replaceEmojiToLottieFrame(CharSequence text, int[] emojiOnly) {
        }

        /**
         * 1:1 chat: no avatar next to bubbles (an avatar would resolve the sender through MessagesController).
         * Group chat: only when the mapper attached our own local avatar drawable (no lookup is made for it).
         */
        @Override
        public boolean needDrawAvatar() {
            return customAvatarDrawable != null && messageOwner != null && !messageOwner.out;
        }

        /** No share button: its click path is Telegram's ShareAlert. */
        @Override
        public boolean needDrawShareButton() {
            return false;
        }

        /** Direction comes from the engine only, never from Telegram's self id or a cache the cell resets. */
        @Override
        public boolean isOutOwner() {
            return messageOwner != null && messageOwner.out;
        }

        /**
         * Every text pass of Telegram's {@code applyEntities} ends here, after {@code addLinks} and
         * {@code addUrlsByPattern} and before {@code generateLayout} builds the layout from the same text. That covers
         * construction, re-layout ({@code checkLayout} on resize or font change), {@code applyNewText} and
         * {@code setQuery}. Swap inline code's pressable span for a plain monospace one, then strip Telegram's link spans
         * here so neither the drawn text nor a tap can reach them.
         */
        @Override
        public boolean addEntitiesToText(CharSequence text, boolean photoViewer, boolean useManualParse) {
            final boolean hasUrls = super.addEntitiesToText(text, photoViewer, useManualParse);
            LinkSpans.restyleCode(text);
            LinkSpans.strip(text);
            return hasUrls;
        }

        /**
         * Backstop in case an upstream change adds link spans outside {@link #addEntitiesToText}: strip again from the
         * text taps read ({@code messageText}) and the text each layout block draws. It counts what it had to remove,
         * so {@link SecuredMessageMapper#selfCheck} notices when the hook above stops running.
         */
        @Override
        public void generateLayout(TLRPC.User fromUser) {
            super.generateLayout(fromUser);
            int removed = LinkSpans.strip(messageText);
            if (textLayoutBlocks != null) {
                for (int i = 0; i < textLayoutBlocks.size(); i++) {
                    final MessageObject.TextLayoutBlock block = textLayoutBlocks.get(i);
                    if (block != null && block.textLayout != null) {
                        removed += LinkSpans.strip(block.textLayout.getText());
                    }
                }
            }
            backstopRemovals += removed;
        }
    }

    /** Spans the {@code generateLayout} backstop removed because the {@code addEntitiesToText} hook missed them. Main thread. */
    private static int backstopRemovals;

    // ---- link spans -------------------------------------------------------------------------------------------

    /**
     * Keeps Telegram's own link spans out of Secured bubbles (research/gaps-audit.md, L4). Runs in every build.
     * <p>
     * Why: for a pending or failed outgoing bubble (negative id, send state not "sent") Telegram's
     * {@code MessageObject.applyEntities} ignores our entities and re-parses the text ({@code useManualParse}):
     * {@code addLinks} adds plain {@link URLSpan}s for http, https, tg and tonsite addresses, and
     * {@code addUrlsByPattern} adds {@code URLSpanNoUnderline} for @mention, #hashtag and $cashtag and
     * {@code URLSpanBotCommand} for /command. Their own {@code onClick} opens t.me through Telegram's Browser.
     * <p>
     * Rule (an allowlist, so a new upstream span type is refused too): a span that is not clickable (emoji, our italic
     * labels, the core's bold, italic, strike, monospace and spoiler styles as {@link TextStyleSpan}) stays. A clickable
     * span stays only when its class is exactly Android's {@link URLSpan} (Telegram's re-parse), Telegram's
     * {@link URLSpanBrowser} (our URL entities) or Telegram's {@link URLSpanReplacement} (our titled links, P9) and its
     * address is a safe web one ({@link SecuredWebUrl}: http or https, no user info, a host with an ASCII form). Every
     * way ChatMessageCell activates one of these (tap, long press, TalkBack's links menu through the cell's own
     * accessibility wrapper) goes to {@code ChatMessageCellDelegate.didPressUrl}, where SecuredChatActivity reads
     * {@code getURL()} (the real address, not the shown title) and asks "Open link?". Their own
     * {@code onClick} (Telegram's Browser) is never called on text-message paths. Everything else is removed, including
     * {@link URLSpanMono} (Telegram's tap copies to the plain clipboard; {@link #restyleCode} keeps its look) and
     * {@link AnimatedEmojiSpan} (Telegram documents). The text itself is never changed and never logged.
     */
    static final class LinkSpans {

        private LinkSpans() {
        }

        /** Whether a span of this class, pointing at this address, may stay in a Secured bubble. Pure. */
        static boolean allowed(Class<?> type, String url) {
            if (type == null) return false;
            if (AnimatedEmojiSpan.class.isAssignableFrom(type) || URLSpanMono.class.isAssignableFrom(type)) return false;
            if (!ClickableSpan.class.isAssignableFrom(type)) return true;
            return (type == URLSpan.class || type == URLSpanBrowser.class || type == URLSpanReplacement.class) && SecuredWebUrl.isSafe(url);
        }

        /**
         * Inline code (our {@code TL_messageEntityCode}) arrives as Telegram's {@link URLSpanMono}: monospace, but also a
         * pressable span. Swaps each for a {@link TextStyleSpan} with the monospace style and nothing to press, so code
         * looks like Telegram's and {@link #strip} finds nothing to remove. Returns how many were swapped. Never throws.
         */
        static int restyleCode(CharSequence text) {
            if (!(text instanceof Spannable)) return 0;
            final Spannable s = (Spannable) text;
            int swapped = 0;
            try {
                for (URLSpanMono mono : s.getSpans(0, s.length(), URLSpanMono.class)) {
                    final int start = s.getSpanStart(mono);
                    final int end = s.getSpanEnd(mono);
                    s.removeSpan(mono);
                    if (start < 0 || end <= start) continue;
                    final TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
                    run.flags = TextStyleSpan.FLAG_STYLE_MONO;
                    run.start = start;
                    run.end = end;
                    s.setSpan(new TextStyleSpan(run), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    swapped++;
                }
            } catch (Throwable ignore) {
                // strip() still removes any URLSpanMono left behind.
            }
            return swapped;
        }

        /** The scheme alone: http or https, any case. The whole rule for a link is {@link SecuredWebUrl#isSafe}. */
        static boolean isWebUrl(String url) {
            return SecuredWebUrl.hasWebScheme(url);
        }

        /** The spans of {@code text} that {@link #allowed} refuses; empty for clean or plain text. Never throws. */
        static List<Object> refused(CharSequence text) {
            final ArrayList<Object> out = new ArrayList<>();
            if (!(text instanceof Spanned)) return out;
            try {
                final Spanned s = (Spanned) text;
                for (Object span : s.getSpans(0, s.length(), Object.class)) {
                    if (span != null && !allowedSpan(span)) out.add(span);
                }
            } catch (Throwable ignore) {
                // Unreadable text: nothing to report. The chat screen's didPressUrl still refuses non-web links.
            }
            return out;
        }

        /** Removes the refused spans in place. Returns how many were removed. Never throws, never logs. */
        static int strip(CharSequence text) {
            if (!(text instanceof Spannable)) return 0;
            final Spannable s = (Spannable) text;
            int removed = 0;
            for (Object span : refused(text)) {
                try {
                    s.removeSpan(span);
                    removed++;
                } catch (Throwable ignore) {
                    // Keep going: one bad span must not leave the others in place.
                }
            }
            return removed;
        }

        private static boolean allowedSpan(Object span) {
            try {
                return allowed(span.getClass(), span instanceof URLSpan ? ((URLSpan) span).getURL() : null);
            } catch (Throwable t) {
                return false; // cannot inspect it: remove it
            }
        }
    }

    // ---- self-check -------------------------------------------------------------------------------------------

    /**
     * Builds sample Secured messages and checks the shape rules above. Returns the list of failures (empty when all
     * pass). Needs an Android context (Telegram's MessageObject uses Theme resources), so it runs on a device or
     * emulator, on the main thread, for example from a debug menu: {@code SecuredMessageMapper.selfCheck(ctx, account)}.
     * Debug builds only (SecuredUi.debugSelfCheck): it builds sample objects and reloads Theme chat resources. The
     * protection it checks, {@link LinkSpans}, runs in every build and fails safe on its own (strip and continue).
     * Run it after every upstream merge: the L4 block fails if Telegram's text parse changed under the hook.
     */
    public static List<String> selfCheck(Context context, int account) {
        final ArrayList<String> failures = new ArrayList<>();
        try {
            Theme.createChatResources(context, false);
            final int backstopBefore = backstopRemovals;
            final SecuredMessageMapper mapper = new SecuredMessageMapper(context, account);
            mapper.setNames("Peer", "Me");
            final String canary = "secured-canary-7f3a";
            final List<ReactionCount> reactions = Collections.singletonList(new ReactionCount("❤", 2, true));
            final QuotePreview quote = new QuotePreview(1L, "quoted " + canary, true);

            // Sentinel properties.
            check(failures, SENTINEL_ID > (1L << 52), "sentinel above 2^52");
            check(failures, DialogObject.isUserDialog(SENTINEL_ID), "sentinel is a plain user dialog");
            check(failures, !DialogObject.isEncryptedDialog(SENTINEL_ID), "sentinel is not a secret chat");
            check(failures, !DialogObject.isFolderDialogId(SENTINEL_ID), "sentinel is not a folder");
            check(failures, SENTINEL_ID != UserConfig.getInstance(account).getClientUserId(), "sentinel is not the Telegram self id");
            check(failures, SENTINEL_ID != UserObject.REPLY_BOT && SENTINEL_ID != UserObject.VERIFY
                    && SENTINEL_ID != UserObject.ANONYMOUS && SENTINEL_ID != 777000L, "sentinel is not a Telegram service id");

            final SecuredMessage delivered = sample(1, true, "hello " + canary + " https://example.com/x", MessageStatus.DELIVERED, null, false, false, reactions);
            final SecuredMessage server = sample(2, true, "one tick", MessageStatus.SENT_TO_SERVER, null, false, false, reactions);
            final SecuredMessage sending = sample(3, true, LINK_SAMPLE, MessageStatus.SENDING, null, false, false, reactions);
            final SecuredMessage failed = sample(4, true, "not sent", MessageStatus.FAILED, null, false, false, reactions);
            final SecuredMessage emoji1 = sample(5, false, "😀", MessageStatus.RECEIVED, null, false, false, reactions);
            final SecuredMessage emoji2 = sample(6, false, "😀😂", MessageStatus.RECEIVED, null, false, false, reactions);
            final SecuredMessage reply = sample(7, false, "a reply", MessageStatus.RECEIVED, quote, false, false, reactions);
            final SecuredMessage forwarded = sample(8, false, "forwarded body", MessageStatus.RECEIVED, null, true, false, reactions);
            // A deleted message that (wrongly) still carries text, a quote and the forwarded flag: none may show.
            final SecuredMessage deleted = sample(9, true, canary, MessageStatus.DELIVERED, quote, true, true, reactions);

            final SecuredMessage[] all = {delivered, server, sending, failed, emoji1, emoji2, reply, forwarded, deleted};
            final MessageObject[] mapped = new MessageObject[all.length];
            for (int i = 0; i < all.length; i++) {
                mapped[i] = mapper.map(all[i]);
                checkShape(failures, "msg" + all[i].getMessageId(), mapped[i], all[i].getOutgoing());
                if (mapped[i].replyMessageObject != null) {
                    checkShape(failures, "reply of msg" + all[i].getMessageId(), mapped[i].replyMessageObject, quote.getOutgoing());
                }
            }

            check(failures, mapped[0].isSent() && !mapped[0].isUnread() && !mapped[0].isSending(), "delivered = two ticks");
            check(failures, mapped[1].isSent() && mapped[1].isUnread(), "sent to server = one tick");
            check(failures, mapped[2].isSending() && !mapped[2].isSent(), "sending = clock");
            check(failures, mapped[3].isSendError(), "failed = error");
            check(failures, !mapped[4].isOutOwner() && mapped[4].isSent(), "incoming is not outgoing");
            check(failures, mapped[6].replyMessageObject != null && "Me".equals(mapped[6].customReplyName), "reply keeps a text quote with our name");
            check(failures, mapped[7].messageOwner.message.startsWith(context.getString(R.string.secchat_forwarded) + "\n")
                    && mapped[7].messageOwner.fwd_from == null, "forwarded is a plain label, no fwd_from");

            final MessageObject d = mapped[8];
            check(failures, context.getString(R.string.secchat_deleted).equals(d.messageOwner.message), "deleted shows only the label");
            check(failures, !d.messageOwner.message.contains(canary) && (d.messageText == null || !d.messageText.toString().contains(canary)),
                    "deleted message has no old text");
            check(failures, d.replyMessageObject == null, "deleted message has no quote");
            check(failures, !mapped[0].messageOwner.message.isEmpty() && hasUrlEntity(mapped[0]), "plain URL becomes a URL entity");

            // L4: pending and failed bubbles make Telegram re-parse the text; sent and incoming ones use our entities.
            // In every state, and after a re-layout, only the https link may stay clickable.
            final MessageStatus[] states = {MessageStatus.SENDING, MessageStatus.FAILED, MessageStatus.SENT_TO_SERVER,
                    MessageStatus.DELIVERED, MessageStatus.RECEIVED};
            for (int i = 0; i < states.length; i++) {
                final boolean outgoing = states[i] != MessageStatus.RECEIVED;
                final MessageObject lm = mapper.map(sample(20 + i, outgoing, LINK_SAMPLE, states[i], null, false, false, reactions));
                final String label = "links " + states[i];
                checkShape(failures, label, lm, outgoing);
                checkOnlyWebLink(failures, label, lm);
                lm.generateLayout(null); // what checkLayout does on a resize or font-size change
                checkOnlyWebLink(failures, label + " after re-layout", lm);
            }

            // P9: the core's formatting, in every state and after a re-layout. A titled link keeps its real address,
            // javascript: never becomes a link, code is monospace with nothing to press, a secret is Telegram's spoiler,
            // and spans out of range or overlapping are dropped (no entity runs past the text).
            for (int i = 0; i < states.length; i++) {
                final boolean outgoing = states[i] != MessageStatus.RECEIVED;
                final MessageObject fm = mapper.map(formattedSample(40 + i, outgoing, states[i]));
                final String label = "formatted " + states[i];
                checkShape(failures, label, fm, outgoing);
                checkFormatted(failures, label, fm);
                fm.generateLayout(null);
                checkFormatted(failures, label + " after re-layout", fm);
            }

            // P9: a blocked member's message is a collapsed row, whatever the engine sent with it.
            final SecuredMessage blocked = new SecuredMessage(42L, 60, false, canary + " " + FMT_URL, 1_700_000_060_000L,
                    MessageStatus.RECEIVED, quote, true, false, false, false, true, reactions, null, null, null, null, false,
                    Collections.singletonMap("Bob", 7L), false, false,
                    new FormattedText(canary + " " + FMT_URL, Collections.singletonList(
                            new TextSpan(canary.length() + 1, canary.length() + 1 + FMT_URL.length(), TextStyle.LINK, FMT_URL))),
                    null, true);
            final MessageObject b = mapper.map(blocked);
            checkShape(failures, "blocked", b, false);
            check(failures, context.getString(R.string.secfmt_blocked).equals(b.messageOwner.message)
                    && (b.messageText == null || !b.messageText.toString().contains(canary)), "blocked row has no text");
            check(failures, b.replyMessageObject == null && (b.messageOwner.flags & TLRPC.MESSAGE_FLAG_EDITED) == 0,
                    "blocked row has no quote or edited mark");
            check(failures, b.messageOwner.entities.size() == 1 && b.messageOwner.entities.get(0) instanceof TLRPC.TL_messageEntityItalic,
                    "blocked row: only the italic label");
            check(failures, !(b.messageText instanceof Spanned)
                    || ((Spanned) b.messageText).getSpans(0, b.messageText.length(), ClickableSpan.class).length == 0, "blocked row has no link");

            // P9: a report row (moderators): the italic reason line, then the reporter's comment, quoting the reported message.
            final SecuredMessage reported = new SecuredMessage(42L, 61, false, "comment", 1_700_000_061_000L,
                    MessageStatus.RECEIVED, quote, false, false, false, false, false, reactions, null, null, null, null, false,
                    Collections.emptyMap(), false, false, null, ReportReason.SPAM, false);
            final MessageObject r = mapper.map(reported);
            checkShape(failures, "report", r, false);
            final String reportLine = reportLabel(context, ReportReason.SPAM);
            check(failures, (reportLine + "\ncomment").equals(r.messageOwner.message) && r.replyMessageObject != null
                    && r.messageOwner.entities.get(0) instanceof TLRPC.TL_messageEntityItalic
                    && r.messageOwner.entities.get(0).offset == 0 && r.messageOwner.entities.get(0).length == reportLine.length(),
                    "report: reason line, comment and the reported message");

            // Review, 28 Nov 2026. One predicate for the bubble and the chat screen's actions: deleted and blocked rows only.
            check(failures, isCollapsed(blocked) && isCollapsed(deleted) && !isCollapsed(reply) && !isCollapsed(reported),
                    "collapsed rows: deleted and blocked messages only");

            // A quote of a blocked member's message reads as their collapsed row, never their text or media kind.
            final MessageObject bq = mapper.map(sample(62, false, "a reply", MessageStatus.RECEIVED,
                    new QuotePreview(1L, "", false, null, true), false, false, reactions));
            checkShape(failures, "quote of a blocked member", bq, false);
            check(failures, bq.replyMessageObject != null
                    && context.getString(R.string.secfmt_blocked).equals(bq.replyMessageObject.messageOwner.message),
                    "quote of a blocked member's message: the blocked label");

            // An address with user info before the host ("https://bank@evil") is never a link: not as the core's titled
            // link, not as a bare address Linkify finds, and not in Telegram's re-parse of a pending bubble.
            final String userInfo = "https://example.com@evil.example/x";
            final String userInfoText = "docs " + userInfo;
            final MessageObject[] userInfoLinks = {
                    mapper.map(formattedIncoming(63, userInfoText, Collections.singletonList(new TextSpan(0, 4, TextStyle.LINK, userInfo)))),
                    mapper.map(formattedIncoming(64, userInfoText, null)),
                    mapper.map(sample(65, true, userInfoText, MessageStatus.SENDING, null, false, false, reactions)),
            };
            for (MessageObject u : userInfoLinks) {
                checkShape(failures, "user info link", u, u.messageOwner.out);
                check(failures, !(u.messageText instanceof Spanned)
                        || ((Spanned) u.messageText).getSpans(0, u.messageText.length(), ClickableSpan.class).length == 0,
                        "user info link: plain text, nothing to tap");
            }

            // Past the secret budget a secret is masked in the text itself, never left to a spoiler Telegram might not draw
            // (it draws them only among the first 100 style spans of a layout).
            final StringBuilder many = new StringBuilder();
            final ArrayList<TextSpan> manySpans = new ArrayList<>();
            for (int i = 0; i < SecuredTextEntities.MAX_ENTITIES_WITH_SECRETS + 20; i++) {
                manySpans.add(new TextSpan(many.length(), many.length() + 1, TextStyle.BOLD));
                many.append("b ");
            }
            manySpans.add(new TextSpan(many.length(), many.length() + canary.length(), TextStyle.SECRET));
            many.append(canary);
            final MessageObject over = mapper.map(formattedIncoming(66, many.toString(), manySpans));
            checkShape(failures, "over the secret budget", over, false);
            check(failures, over.messageOwner.message.length() == many.length() && !over.messageOwner.message.contains(canary)
                    && (over.messageText == null || !over.messageText.toString().contains(canary)),
                    "over the secret budget: the secret is masked in the text");
            boolean spoilerLeft = false;
            for (TLRPC.MessageEntity e : over.messageOwner.entities) {
                if (e instanceof TLRPC.TL_messageEntitySpoiler) spoilerLeft = true;
            }
            check(failures, !spoilerLeft, "over the secret budget: no spoiler entity left");

            check(failures, backstopRemovals == backstopBefore, "link spans are removed in addEntitiesToText (backstop unused)");

            // Group bubble: member name, colour and avatar fields only; the sentinel stays the only peer id.
            final SecuredMessageMapper group = new SecuredMessageMapper(context, account);
            group.setKind(ChatKind.GROUP);
            final SecuredMessage gm = new SecuredMessage(GROUP_CHAT_ID_BASE_FOR_CHECK, 1, false, "hi " + canary, 1_700_000_000_000L,
                    MessageStatus.RECEIVED, null, false, false, false, false, false, Collections.emptyList(), null,
                    new MessageSender(7L, "Alice", MemberRole.ADMIN), null);
            final MessageObject g = group.map(gm);
            checkShape(failures, "group msg", g, false, true);
            check(failures, "Alice".equals(g.customName) && g.overrideLinkColor == AvatarDrawable.getColorIndex(Kit.colorKey("Alice"))
                    && g.customAvatarDrawable != null && g.needDrawAvatar(), "group bubble: name, colour, avatar");
            check(failures, g.messageOwner.from_id.user_id == SENTINEL_ID, "group bubble: sentinel sender");

            // Edit round trip (composer): a message's own styles write back to exactly the markdown it was sent as.
            // A bare address the core linked by itself must stay a bare address, never [url](url) (review, 27 Nov 2026).
            final String[][] trips = {
                    {"see https://g.co ok", "4", "16", "LINK", "https://g.co"},
                    {"https://en.wikipedia.org/wiki/Rust_(language)", "0", "45", "LINK", "https://en.wikipedia.org/wiki/Rust_(language)"},
                    {"*bold* and _it_", "-", "-", "-", "-"},
            };
            for (String[] t : trips) {
                final FormattedText ft;
                if ("-".equals(t[1])) {
                    ft = new FormattedText("bold and it", java.util.Arrays.asList(
                            new TextSpan(0, 4, TextStyle.BOLD), new TextSpan(9, 11, TextStyle.ITALIC)));
                } else {
                    ft = new FormattedText(t[0], Collections.singletonList(
                            new TextSpan(Integer.parseInt(t[1]), Integer.parseInt(t[2]), TextStyle.valueOf(t[3]), t[4])));
                }
                check(failures, t[0].equals(SecuredMarkdownWriter.toMarkdown(SecuredMarkdownWriter.toSpannable(ft))),
                        "edit round trip keeps the sent markdown (" + t[3] + ")");
            }
        } catch (Throwable t) {
            failures.add("self-check crashed: " + t.getClass().getSimpleName());
        }
        return failures;
    }

    private static final long GROUP_CHAT_ID_BASE_FOR_CHECK = app.encrogram.core.api.SecuredEngineKt.GROUP_CHAT_ID_BASE + 1;

    /** Everything Telegram's parse links (mention, hashtag, cashtag, bot command) plus one real web link. */
    static final String LINK_SAMPLE = "@durov #tag $USD /start https://example.com";
    static final String LINK_SAMPLE_URL = "https://example.com";

    /** P9 sample, as the core shows {@code *bold* [docs](…/docs) [click](javascript:…) `code` #secret# https://example.com/a}. */
    static final String FMT_TEXT = "bold docs click code secret https://example.com/a";
    static final int FMT_TITLE_START = 5;    // "docs"
    static final int FMT_CODE_START = 16;    // "code"
    static final int FMT_SECRET_START = 21;  // "secret"
    static final int FMT_URL_START = 28;     // "https://example.com/a"
    static final String FMT_TITLE_URL = "https://example.com/docs";
    static final String FMT_URL = "https://example.com/a";

    /** An incoming text message with the core's formatting ({@code spans}), or none ({@code null}). */
    private static SecuredMessage formattedIncoming(long id, String text, List<TextSpan> spans) {
        return new SecuredMessage(42L, id, false, text, 1_700_000_000_000L + id * 1000L, MessageStatus.RECEIVED, null,
                false, false, false, false, false, Collections.emptyList(), null, null, null, null, false,
                Collections.emptyMap(), false, false, spans == null ? null : new FormattedText(text, spans), null, false);
    }

    private static SecuredMessage formattedSample(long id, boolean out, MessageStatus status) {
        final List<TextSpan> spans = Arrays.asList(
                new TextSpan(-1, 2, TextStyle.ITALIC),                                   // starts before the text: dropped
                new TextSpan(0, 4, TextStyle.BOLD),
                new TextSpan(2, 6, TextStyle.STRIKE),                                    // overlaps "bold": dropped
                new TextSpan(FMT_TITLE_START, FMT_TITLE_START + 4, TextStyle.LINK, FMT_TITLE_URL),
                new TextSpan(10, 15, TextStyle.LINK, "javascript:alert(1)"),             // not a web address: plain text
                new TextSpan(FMT_CODE_START, FMT_CODE_START + 4, TextStyle.CODE),
                new TextSpan(FMT_SECRET_START, FMT_SECRET_START + 6, TextStyle.SECRET),
                new TextSpan(FMT_URL_START, FMT_TEXT.length(), TextStyle.LINK, FMT_URL),
                new TextSpan(FMT_URL_START + 2, FMT_TEXT.length() + 10, TextStyle.BOLD)); // runs past the end: dropped
        final String raw = "*bold* [docs](" + FMT_TITLE_URL + ") [click](javascript:alert(1)) `code` #secret# " + FMT_URL;
        return new SecuredMessage(42L, id, out, raw, 1_700_000_000_000L + id * 1000L, status, null,
                false, false, out, out, false, Collections.emptyList(), null, null, null, null, false,
                Collections.emptyMap(), false, false, new FormattedText(FMT_TEXT, spans), null, false);
    }

    /** The P9 sample shows without markers; its only clickable spans are the two web links, each with its real address. */
    private static void checkFormatted(List<String> failures, String label, MessageObject mo) {
        if (!(mo.messageText instanceof Spanned)) {
            failures.add(label + ": text not spanned");
            return;
        }
        final Spanned s = (Spanned) mo.messageText;
        check(failures, FMT_TEXT.equals(s.toString()), label + ": shows the text without markers");
        String titled = null;
        String plain = null;
        boolean other = false;
        for (ClickableSpan c : s.getSpans(0, s.length(), ClickableSpan.class)) {
            final String url = c instanceof URLSpan ? ((URLSpan) c).getURL() : null;
            final int start = s.getSpanStart(c);
            final boolean ok = url != null && LinkSpans.allowed(c.getClass(), url);
            if (ok && start == FMT_TITLE_START) titled = url;
            else if (ok && start == FMT_URL_START) plain = url;
            else other = true;
        }
        check(failures, FMT_TITLE_URL.equals(titled), label + ": titled link keeps its real address");
        check(failures, FMT_URL.equals(plain), label + ": plain web link");
        check(failures, !other, label + ": no other clickable span (javascript: stays text)");
        check(failures, s.getSpans(0, s.length(), URLSpanMono.class).length == 0 && hasStyle(s, FMT_CODE_START, TextStyleSpan.FLAG_STYLE_MONO),
                label + ": code is monospace with nothing to press");
        check(failures, hasStyle(s, FMT_SECRET_START, TextStyleSpan.FLAG_STYLE_SPOILER), label + ": secret is a spoiler");
    }

    private static boolean hasStyle(Spanned s, int at, int flag) {
        for (TextStyleSpan t : s.getSpans(at, at + 1, TextStyleSpan.class)) {
            if ((t.getStyleFlags() & flag) != 0) return true;
        }
        return false;
    }

    /** The L4 sample keeps exactly one clickable span: the https link, of a kind our "Open link?" flow handles. */
    private static void checkOnlyWebLink(List<String> failures, String label, MessageObject mo) {
        if (!(mo.messageText instanceof Spanned)) {
            failures.add(label + ": no link span (text not spanned)");
            return;
        }
        final Spanned s = (Spanned) mo.messageText;
        final ClickableSpan[] links = s.getSpans(0, s.length(), ClickableSpan.class);
        final String url = links.length == 1 && links[0] instanceof URLSpan ? ((URLSpan) links[0]).getURL() : null;
        check(failures, url != null && LINK_SAMPLE_URL.equals(url) && LinkSpans.allowed(links[0].getClass(), url),
                label + ": only the https link is clickable");
    }

    /** No refused span in the text taps read or in the text any layout block draws. */
    private static void checkNoTelegramSpans(List<String> failures, String label, MessageObject mo) {
        check(failures, LinkSpans.refused(mo.messageText).isEmpty(), label + ": no Telegram link spans");
        if (mo.textLayoutBlocks == null) return;
        for (int i = 0; i < mo.textLayoutBlocks.size(); i++) {
            final MessageObject.TextLayoutBlock b = mo.textLayoutBlocks.get(i);
            check(failures, b == null || b.textLayout == null || LinkSpans.refused(b.textLayout.getText()).isEmpty(),
                    label + ": no Telegram link spans in the drawn text");
        }
    }

    private static boolean hasUrlEntity(MessageObject mo) {
        for (TLRPC.MessageEntity e : mo.messageOwner.entities) {
            if (e instanceof TLRPC.TL_messageEntityUrl) return true;
        }
        return false;
    }

    private static SecuredMessage sample(long id, boolean out, String text, MessageStatus status, QuotePreview quote,
                                         boolean forwarded, boolean deleted, List<ReactionCount> reactions) {
        return new SecuredMessage(42L, id, out, text, 1_700_000_000_000L + id * 1000L, status, quote,
                true, deleted, out, out, forwarded, reactions, null);
    }

    private static void checkShape(List<String> failures, String label, MessageObject mo, boolean out) {
        checkShape(failures, label, mo, out, false);
    }

    private static void checkShape(List<String> failures, String label, MessageObject mo, boolean out, boolean group) {
        final TLRPC.Message o = mo.messageOwner;
        check(failures, mo instanceof SecuredMessageObject, label + ": restricted subclass");
        check(failures, o != null && o.getClass() == TLRPC.TL_message.class, label + ": plain TL_message");
        if (o == null) return;
        check(failures, o.media instanceof TLRPC.TL_messageMediaEmpty && o.media.webpage == null
                && o.media.document == null && o.media.photo == null, label + ": no media, no webpage");
        check(failures, o.reactions == null, label + ": no Telegram reactions");
        check(failures, o.fwd_from == null && o.reply_to == null && o.reply_markup == null && o.replies == null
                && o.via_bot_id == 0 && o.grouped_id == 0 && o.ttl == 0 && o.effect == 0 && o.rich_message == null
                && o.summary_from_language == null && o.restriction_reason.isEmpty(), label + ": no Telegram-only fields");
        check(failures, (o.flags & TLRPC.MESSAGE_FLAG_HAS_VIEWS) == 0, label + ": no views (no views request)");
        for (TLRPC.MessageEntity e : o.entities) {
            final Class<?> c = e.getClass();
            check(failures, c == TLRPC.TL_messageEntityUrl.class || c == TLRPC.TL_messageEntityItalic.class
                            || c == TLRPC.TL_messageEntityBold.class || c == TLRPC.TL_messageEntityStrike.class
                            || c == TLRPC.TL_messageEntityCode.class || c == TLRPC.TL_messageEntitySpoiler.class
                            || (c == TLRPC.TL_messageEntityTextUrl.class && SecuredWebUrl.isSafe(e.url)),
                    label + ": only URL, web text URL, italic, bold, strike, inline code and spoiler entities");
            check(failures, e.offset >= 0 && e.length > 0 && o.message != null && e.offset + e.length <= o.message.length(),
                    label + ": entities inside the text");
        }
        if (mo.messageText instanceof Spanned) {
            final Spanned s = (Spanned) mo.messageText;
            check(failures, s.getSpans(0, s.length(), AnimatedEmojiSpan.class).length == 0, label + ": no custom or animated emoji");
        }
        checkNoTelegramSpans(failures, label, mo);
        check(failures, mo.emojiAnimatedSticker == null && mo.emojiAnimatedStickerId == null, label + ": no emoji sticker");
        check(failures, mo.getDocument() == null && (mo.photoThumbs == null || mo.photoThumbs.isEmpty()), label + ": no document or thumbs");
        check(failures, mo.type == MessageObject.TYPE_TEXT || mo.type == MessageObject.TYPE_EMOJIS, label + ": text type");
        check(failures, mo.getDialogId() == SENTINEL_ID, label + ": sentinel dialog id");
        check(failures, o.peer_id != null && o.peer_id.user_id == SENTINEL_ID && o.from_id != null
                && o.from_id.user_id == SENTINEL_ID, label + ": sentinel peer and sender");
        check(failures, !mo.isSaved && (group || !mo.needDrawAvatar()) && !mo.needDrawShareButton(), label + ": no saved, avatar or share");
        check(failures, mo.isOutOwner() == out, label + ": direction from the engine");
    }

    private static void check(List<String> failures, boolean ok, String what) {
        if (!ok) failures.add(what);
    }
}
