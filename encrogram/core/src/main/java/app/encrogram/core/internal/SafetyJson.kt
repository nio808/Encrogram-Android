package app.encrogram.core.internal

import app.encrogram.core.api.ReportReason
import org.json.JSONObject

/**
 * The core's JSON for member blocks and reports (product v1, P11), read for [CoreJson]. Pure. Shapes from chat core
 * 7.0.0.12: GroupMember.memberSettings {showMessages} and blockedByAdmin (Types.hs:1114-1123, :1283-1286, defaultJSON),
 * CIDeleted {type: deleted | blocked | blockedByAdmin | moderated} (Messages.hs:1281-1295, :1399), CIRcvBlocked content
 * `rcvBlocked` (CIContent.hs:169, :506), MCReport {type: report, text, reason} (Protocol.hs:763, :923).
 */
internal object SafetyJson {

    /** ReportReason's wire word (strEncode, Protocol.hs:311-318). */
    fun reasonWord(reason: ReportReason): String = when (reason) {
        ReportReason.SPAM -> "spam"
        ReportReason.ILLEGAL_CONTENT -> "content"
        ReportReason.COMMUNITY_RULES -> "community"
        ReportReason.PROFILE -> "profile"
        ReportReason.OTHER -> "other"
    }

    /** A wire word back to [ReportReason]; a word newer than this reader (RRUnknown, Protocol.hs:326) is [ReportReason.OTHER]. */
    fun reasonOf(word: String?): ReportReason = when (word) {
        "spam" -> ReportReason.SPAM
        "content" -> ReportReason.ILLEGAL_CONTENT
        "community" -> ReportReason.COMMUNITY_RULES
        "profile" -> ReportReason.PROFILE
        else -> ReportReason.OTHER
    }

    /** The reason of an MCReport msgContent `{type: "report", text, reason}`, else null. */
    fun reportOf(msgContent: JSONObject?): ReportReason? =
        if (msgContent != null && CoreJson.tagOf(msgContent) == "report") reasonOf(msgContent.str("reason")) else null

    /** You hid this member's messages on this phone: memberSettings.showMessages is false (memberBlocked, Types.hs:1229-1230). */
    fun blockedByMe(member: JSONObject?): Boolean = member?.optJSONObject("memberSettings")?.optBoolean("showMessages", true) == false

    /** A moderator hid this member's messages for everyone (GroupMember.blockedByAdmin, from member_restriction). */
    fun blockedByAdmin(member: JSONObject?): Boolean = member?.optBoolean("blockedByAdmin", false) == true

    /**
     * How a received group item stands with member blocks. [marked]: the core stored it as a blocked member's
     * (itemDeleted blocked / blockedByAdmin, or the `rcvBlocked` placeholder that replaces the content when fullDelete
     * is on, Subscriber.hs:2196-2204); such an item is not "deleted". [hidden]: shown as a collapsed row
     * ([app.encrogram.core.api.SecuredMessage.blockedSender]), never with its text.
     */
    class Block(val marked: Boolean, val hidden: Boolean) {
        val placeholder: Boolean get() = marked && hidden
    }

    private val NONE = Block(marked = false, hidden = false)

    /**
     * [sender]: the item's chatDir.groupMember, read by the core as the member is now (getGroupChatItem joins
     * group_members, Store/Messages.hs:3072-3093). So messages sent before a block are hidden too while it lasts, and a
     * message you hid for yourself ([CIDeleted] `blocked`, content kept, markGroupChatItemBlocked :2977-2989) shows
     * again once you unblock. An admin's block stays on what it covered: its placeholder holds no content
     * (updateGroupCIBlockedByAdmin, :2907-2922).
     */
    fun blockOf(meta: JSONObject, contentType: String?, sender: JSONObject?): Block {
        val deletedTag = CoreJson.tagOf(meta.opt("itemDeleted"))
        val byAdminMark = deletedTag == "blockedByAdmin" || contentType == "rcvBlocked"
        val marked = byAdminMark || deletedTag == "blocked"
        val hidden = byAdminMark || blockedByMe(sender) || blockedByAdmin(sender)
        return if (!marked && !hidden) NONE else Block(marked, hidden)
    }

    /**
     * The WHOLE GroupMemberSettings for `/_member settings` ([Commands.setMemberSettings]): the member's current one
     * with showMessages set, so a field a newer core adds is kept. [current] is the member's memberSettings.
     */
    fun memberSettingsUpdate(current: String?, showMessages: Boolean): JSONObject {
        val base = try {
            if (current.isNullOrEmpty()) JSONObject() else JSONObject(current)
        } catch (e: org.json.JSONException) {
            JSONObject()
        }
        return base.put("showMessages", showMessages)
    }

    /**
     * Our group chat id for a report that arrived in a member-support scope: chatInfo `{type: group, groupInfo,
     * groupChatScope: {type: memberSupport, ...}}` (Messages.hs:204-206) with a live MCReport item. Received reports
     * are stored in the reporter's support scope (mkGetMessageChatScope, Internal.hs:1864-1867), which [CoreJson.groupIdOf]
     * never accepts; only reports pass here. Every other support-scope item stays out, and so does a deleted report.
     */
    fun scopedReportChatId(chatInfo: JSONObject?, chatItem: JSONObject?): Long? {
        if (chatInfo == null || chatItem == null || CoreJson.tagOf(chatInfo) != "group") return null
        if (CoreJson.tagOf(chatInfo.opt("groupChatScope")) != "memberSupport") return null
        val content = chatItem.optJSONObject("content") ?: return null
        val type = CoreJson.tagOf(content)
        if (type != "rcvMsgContent" && type != "sndMsgContent") return null
        if (reportOf(content.optJSONObject("msgContent")) == null) return null
        val meta = chatItem.optJSONObject("meta") ?: return null
        if (meta.has("itemDeleted") && !meta.isNull("itemDeleted")) return null
        val g = chatInfo.optJSONObject("groupInfo") ?: return null
        if (g.optBoolean("useRelays", false)) return null
        return g.optLong("groupId", 0L).takeIf { it > 0 }?.let { CoreJson.groupChatId(it) }
    }

    /**
     * `groupChatItemsDeleted` {groupInfo, chatItemIDs, byUser, member_} (Controller.hs:935): reports marked deleted when
     * the message they report is moderated (markMessageReportsDeleted, Commands.hs:4103, Subscriber.hs:2444-2447) or
     * moderators archive them. Our chat id and the item ids, or null.
     */
    fun groupItemsDeleted(body: JSONObject): Pair<Long, List<Long>>? {
        val groupId = body.optJSONObject("groupInfo")?.takeIf { !it.optBoolean("useRelays", false) }
            ?.optLong("groupId", 0L)?.takeIf { it > 0 } ?: return null
        val arr = body.optJSONArray("chatItemIDs") ?: return null
        val ids = ArrayList<Long>(arr.length())
        for (i in 0 until arr.length()) arr.optLong(i, 0L).takeIf { it > 0 }?.let { ids.add(it) }
        return if (ids.isEmpty()) null else CoreJson.groupChatId(groupId) to ids
    }
}
