package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;

import app.encrogram.core.api.ChatKind;
import app.encrogram.core.api.ChatSummary;
import app.encrogram.core.api.MediaKind;
import app.encrogram.core.api.MemberRole;
import app.encrogram.core.api.MessageStatus;
import app.encrogram.core.api.SecuredEngineKt;

/**
 * H10: only a real message gives the row a time to read; status lines do not. A locked chat: "Locked", no preview, no
 * draft. Plus the existing self-check.
 */
public class ChatRowMapperTest {

    private final ChatRowMapper.Labels labels = new ChatRowMapper.Labels("Connecting…", "No messages yet");
    private static final long NOW = 1_700_000_000_000L;

    @Test
    public void emptyChatHasNoTime() {
        final ChatRowMapper.Row r = ChatRowMapper.map(new ChatSummary(3, "Cy", null, 0, 0, false, true, false, null, false, false, false, null), labels, NOW);
        assertEquals("No messages yet", r.message);
        assertFalse(r.timed);
    }

    @Test
    public void connectingRowHasNoTime() {
        final ChatRowMapper.Row r = ChatRowMapper.map(new ChatSummary(2, "Bob", "secret", 0, 0, true, false, true, MessageStatus.SENDING, false, false, false, null), labels, NOW);
        assertEquals("Connecting…", r.message);
        assertFalse(r.timed);
    }

    @Test
    public void realMessageHasTime() {
        final ChatRowMapper.Row r = ChatRowMapper.map(new ChatSummary(1, "Ann", "hi", 1000, 1, false, true, false, MessageStatus.RECEIVED, false, false, false, null), labels, NOW);
        assertTrue(r.timed);
    }

    @Test
    public void selfCheckPasses() {
        assertEquals(Collections.emptyList(), ChatRowMapper.selfCheck());
    }

    // ---- a locked chat (a group's password to open, or the passcode) ---------------------------------------------------

    /** A group row as the engine would give it, with the preview fields still set (to prove the row never uses them). */
    private static ChatSummary group(long id, boolean contentLocked, boolean invited) {
        return new ChatSummary(id, "Club", "secret", 1000L, 2, false, true, true, MessageStatus.DELIVERED, false, false, false, null,
                ChatKind.GROUP, 3, MemberRole.MEMBER, true, "Ann", invited, null, false, MediaKind.IMAGE, false, null,
                false, true, contentLocked);
    }

    @Test
    public void lockedRowSaysLockedAndNothingElse() {
        final ChatRowMapper.Row r = ChatRowMapper.map(group(SecuredEngineKt.GROUP_CHAT_ID_BASE + 70, true, false), labels, NOW);
        assertTrue(r.locked);
        assertEquals(labels.locked, r.message);
        assertFalse("no You:", r.outgoing);
        assertEquals(ChatRowMapper.Tick.NONE, r.tick);
        assertFalse("no time read with Locked", r.timed);
        assertEquals("the unread count is not content", 2, r.unread);
        assertEquals("Club", r.name);
    }

    @Test
    public void theLockedLabelComesFromTheScreen() {
        final ChatRowMapper.Labels l = new ChatRowMapper.Labels("Connecting…", "No messages yet");
        l.locked = "Gesperrt";
        assertEquals("Gesperrt", ChatRowMapper.map(group(SecuredEngineKt.GROUP_CHAT_ID_BASE + 71, true, false), l, NOW).message);
    }

    @Test
    public void lockedRowNeverShowsADraft() {
        final long id = SecuredEngineKt.GROUP_CHAT_ID_BASE + 72;
        SecuredUi.setDraft(id, "meet at six", null, "Draft: ");
        try {
            final ChatRowMapper.Row locked = ChatRowMapper.map(group(id, true, false), labels, NOW);
            assertEquals(labels.locked, locked.message);
            // The same chat opened: the draft shows again (it was kept, only not shown).
            final ChatRowMapper.Row open = ChatRowMapper.map(group(id, false, false), labels, NOW);
            assertEquals("Draft: meet at six", open.message);
            assertFalse(open.locked);
        } finally {
            SecuredUi.setDraft(id, "", null, null);
        }
    }

    @Test
    public void aLockedRowIsRedrawnWhenItOpens() {
        final long id = SecuredEngineKt.GROUP_CHAT_ID_BASE + 73;
        final ChatRowMapper.Row locked = ChatRowMapper.map(group(id, true, false), labels, NOW);
        final ChatRowMapper.Row open = ChatRowMapper.map(group(id, false, false), labels, NOW);
        assertFalse(locked.sameAs(open));
        assertTrue(locked.sameAs(ChatRowMapper.map(group(id, true, false), labels, NOW)));
    }

    @Test
    public void anInvitationStillSaysInvitation() {
        // Nothing of the group shows either way; the invitation is what can be acted on.
        final ChatRowMapper.Row r = ChatRowMapper.map(group(SecuredEngineKt.GROUP_CHAT_ID_BASE + 74, true, true), labels, NOW);
        assertEquals(labels.invitation, r.message);
    }

    @Test
    public void aLockedContactRowIsLockedToo() {
        // Under the passcode every chat is withheld; the row says the same.
        final ChatSummary contact = new ChatSummary(75, "Ann", "hi", 1000L, 0, false, true, true, MessageStatus.DELIVERED, false, false,
                false, null, ChatKind.DIRECT, null, null, true, null, false, null, false, null, false, null, false, false, true);
        final ChatRowMapper.Row r = ChatRowMapper.map(contact, labels, NOW);
        assertTrue(r.locked);
        assertEquals(labels.locked, r.message);
    }
}
