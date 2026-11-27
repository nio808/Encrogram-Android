package app.encrogram.core.internal

/**
 * JSON for member blocks and reports (P11), shaped after chat core 7.0.0.12: GroupMember (Types.hs:1114-1148,
 * memberSettings and blockedByAdmin), ChatItem (Messages.hs) with CIDeleted (`blocked`, `blockedByAdmin`), the
 * `rcvBlocked` placeholder and MCReport content, and ChatInfo with a member-support scope (Messages.hs:204-206).
 */
internal object SafetySamples {

    const val GROUP_ID = 3L

    fun member(
        id: Long,
        name: String,
        role: String = "member",
        status: String = "connected",
        showMessages: Boolean = true,
        blockedByAdmin: Boolean = false,
        settingsExtra: String = "",
    ) = """
        {"groupMemberId":$id,"groupId":$GROUP_ID,"memberId":"bWVt$id","memberRole":"$role","memberCategory":"invitee",
         "memberStatus":"$status","memberSettings":{"showMessages":$showMessages$settingsExtra},"blockedByAdmin":$blockedByAdmin,
         "invitedBy":{"type":"user"},"localDisplayName":"${name.lowercase()}",
         "memberProfile":{"profileId":${id + 20},"displayName":"$name","fullName":"","localAlias":""},
         "memberContactId":null,"memberContactProfileId":${id + 20},
         "createdAt":"2026-11-08T09:00:00Z","updatedAt":"2026-11-08T09:00:00Z"}"""

    val bob = member(5, "Bob")
    val carol = member(6, "Carol", role = "moderator")
    val dan = member(7, "Dan", role = "admin")
    val bobHidden = member(5, "Bob", showMessages = false)
    val bobBlockedByAdmin = member(5, "Bob", blockedByAdmin = true)

    fun text(text: String, dir: String = "rcv") = """{"type":"${dir}MsgContent","msgContent":{"type":"text","text":"$text"}}"""

    fun report(comment: String, reason: String = "spam", dir: String = "rcv") =
        """{"type":"${dir}MsgContent","msgContent":{"type":"report","text":"$comment","reason":"$reason"}}"""

    const val RCV_BLOCKED = """{"type":"rcvBlocked"}"""

    fun quote(itemId: Long, text: String, from: String = bob) =
        """{"chatDir":{"type":"groupRcv","groupMember":$from},"itemId":$itemId,"sharedMsgId":"cXVvdGVk","sentAt":"2026-11-08T09:59:00Z",
            "content":{"type":"text","text":"$text"}}"""

    /**
     * A group item. [from] null: our own (groupSnd). [deleted]: a CIDeleted tag (`deleted`, `blocked`, `blockedByAdmin`).
     * [second] sets the item time (2026-11-08T10:00:SS, wrapping at 60 minutes from 10:00).
     */
    fun item(
        id: Long,
        content: String,
        from: String? = bob,
        status: String = if (from == null) "sndSent" else "rcvNew",
        itemText: String = "",
        deleted: String? = null,
        quoted: String? = null,
        shared: Boolean = true,
        second: Long = id,
    ): String {
        val dir = if (from == null) """{"type":"groupSnd"}""" else """{"type":"groupRcv","groupMember":$from}"""
        val minute = (second / 60).toString().padStart(2, '0')
        val sec = (second % 60).toString().padStart(2, '0')
        return """
        {"chatDir":$dir,
         "meta":{"itemId":$id,"itemTs":"2026-11-08T10:$minute:${sec}Z","itemText":"$itemText","itemStatus":{"type":"$status"},
           ${if (shared) "\"itemSharedMsgId\":\"c2hhcmVk$id\"," else ""}
           ${if (deleted != null) "\"itemDeleted\":{\"type\":\"$deleted\",\"deletedTs\":\"2026-11-08T10:30:00Z\"}," else ""}
           "itemEdited":false,"userMention":false,"hasLink":false,"deletable":true,"editable":true,
           "showGroupAsSender":false,"createdAt":"2026-11-08T10:00:00Z","updatedAt":"2026-11-08T10:00:00Z"},
         "content":$content,"mentions":{},
         ${if (quoted != null) "\"quotedItem\":$quoted," else ""}
         "reactions":[{"reaction":{"type":"emoji","emoji":"👍"},"userReacted":false,"totalReacted":1}]}"""
    }

    /** A group ChatInfo; [scope]: the member-support scope of member 5 (a report's home). */
    fun chatInfo(info: String, scope: Boolean = false) =
        """{"type":"group","groupInfo":$info${if (scope) ""","groupChatScope":{"type":"memberSupport","groupMember_":$bob}""" else ""}}"""

    fun aChatItem(info: String, item: String, scope: Boolean = false) = """{"chatInfo":${chatInfo(info, scope)},"chatItem":$item}"""

    fun newItems(vararg aChatItems: String) =
        """{"result":{"type":"newChatItems","user":${FakeCore.USER},"chatItems":[${aChatItems.joinToString(",")}]}}"""

    /** `apiChat` for the group (no scope: a main page or a `content=report` page alike). */
    fun apiChat(info: String, vararg items: String) = """{"result":{"type":"apiChat","user":${FakeCore.USER},"chat":{
        "chatInfo":${chatInfo(info)},"chatItems":[${items.joinToString(",")}],
        "chatStats":{"unreadCount":0,"unreadMentions":0,"reportsCount":0,"minUnreadItemId":0,"unreadChat":false}}}}"""

    /** `groupMembers` {group: {groupInfo, members}} (Controller.hs:822). */
    fun members(info: String, vararg members: String) =
        """{"result":{"type":"groupMembers","user":${FakeCore.USER},"group":{"groupInfo":$info,"members":[${members.joinToString(",")}]}}}"""

    fun groupItemsDeleted(info: String, vararg ids: Long) =
        """{"result":{"type":"groupChatItemsDeleted","user":${FakeCore.USER},"groupInfo":$info,"chatItemIDs":[${ids.joinToString(",")}],
            "byUser":false}}"""

    fun commandError(message: String) = """{"error":{"type":"error","errorType":{"type":"commandError","message":"$message"}}}"""

    fun chatError(type: String) = """{"error":{"type":"error","errorType":{"type":"$type"}}}"""
}
