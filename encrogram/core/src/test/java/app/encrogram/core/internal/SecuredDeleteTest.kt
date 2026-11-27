package app.encrogram.core.internal

import app.encrogram.core.api.SecuredError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Delete Secured profile" (P11): the personal link first (stopped when it isn't proven gone, unless the user chose
 * "Delete anyway"), the server copy next, nothing touched when that fails, then backup off and the reset. What stayed is
 * said in two slots: the link's and the backup copies'.
 */
class SecuredDeleteTest {

    private class Steps(
        private val on: Boolean,
        private val copy: ServerCopy = ServerCopy.DELETED,
        private val resetError: SecuredError? = null,
        private val link: MyLinkRemoval = MyLinkRemoval.NONE,
        private val old: OldCopies = OldCopies.NONE_LEFT,
    ) : SecuredDelete.Steps {
        val log = ArrayList<String>()
        var stayed: SecuredError? = null

        override fun removeMyLink(): MyLinkRemoval {
            if (link != MyLinkRemoval.NONE) log.add("link")
            return link
        }
        override fun backupOn() = on
        override fun removeServerCopy(): ServerCopy {
            log.add("server")
            return copy
        }
        override fun turnOffBackup(stayed: SecuredError?) {
            log.add("backup_off")
            this.stayed = stayed
        }
        override fun removeOldCopies(): OldCopies {
            log.add("old_copies")
            return old
        }
        override fun reset(done: (SecuredError?) -> Unit) {
            log.add("reset")
            done(resetError)
        }
    }

    private fun delete(steps: Steps, linkMayStay: Boolean = false): Pair<Int, SecuredError?> {
        var calls = 0
        var result: SecuredError? = null
        SecuredDelete(steps).run(linkMayStay) { calls++; result = it }
        return calls to result
    }

    @Test
    fun thePersonalLinkGoesBeforeAnything() {
        val s = Steps(on = true, link = MyLinkRemoval.DELETED)
        val (_, error) = delete(s)
        assertEquals(listOf("link", "old_copies", "server", "backup_off", "reset"), s.log)
        assertNull(error)
    }

    @Test
    fun aLinkNotProvenGoneDeletesNothing() {
        val s = Steps(on = true, link = MyLinkRemoval.NOT_CONFIRMED)
        val (calls, error) = delete(s)
        assertEquals("only the link step ran", listOf("link"), s.log)
        assertEquals(1, calls)
        assertEquals(SecuredError.Kind.LINK_NOT_CONFIRMED, error!!.kind)
        assertEquals(ErrorMapper.LINK_NOT_CONFIRMED, error.message)
        assertEquals(ErrorMapper.linkNotConfirmed(), error)
    }

    @Test
    fun deleteAnywayGoesOnAndSaysTheLinkMayStay() {
        for (on in listOf(true, false)) {
            val s = Steps(on = on, link = MyLinkRemoval.NOT_CONFIRMED)
            val (calls, error) = delete(s, linkMayStay = true)
            assertEquals(if (on) listOf("link", "old_copies", "server", "backup_off", "reset") else listOf("link", "old_copies", "reset"), s.log)
            assertEquals(1, calls)
            assertEquals(ErrorMapper.MY_LINK_STAYED, error!!.message)
            // A finished Delete: never the stopped Delete's kind, never NETWORK (a screen may replace that text).
            assertEquals(SecuredError.Kind.ENGINE, error.kind)
            assertNull("the backup state hears only about backup copies", s.stayed)
        }
    }

    @Test
    fun deleteAnywayChangesNothingForALinkProvenGoneOrNone() {
        for (link in listOf(MyLinkRemoval.NONE, MyLinkRemoval.DELETED)) {
            assertNull(delete(Steps(on = true, link = link), linkMayStay = true).second)
        }
    }

    @Test
    fun deleteAnywayDoesntSkipTheBackupStops() {
        val s = Steps(on = true, link = MyLinkRemoval.NOT_CONFIRMED, copy = ServerCopy.FAILED)
        assertEquals(ErrorMapper.DELETE_SERVER_COPY_FAILED, delete(s, linkMayStay = true).second!!.message)
        assertEquals(listOf("link", "old_copies", "server"), s.log)
        val old = Steps(on = false, link = MyLinkRemoval.NOT_CONFIRMED, old = OldCopies.KEY_BUSY)
        assertEquals(ErrorMapper.keystoreBusy(), delete(old, linkMayStay = true).second)
    }

    @Test
    fun aLinkAndABackupCopyThatStayedAreBothSaid() {
        // Before: one slot, so the copy's note hid the link's (or the other way round).
        val kept = Steps(on = true, copy = ServerCopy.KEPT, link = MyLinkRemoval.NOT_CONFIRMED)
        val (_, error) = delete(kept, linkMayStay = true)
        assertEquals(ErrorMapper.SERVER_COPY_KEPT + " " + ErrorMapper.MY_LINK_ALSO_STAYED, error!!.message)
        assertEquals(SecuredError.Kind.NOT_ALLOWED, error.kind)
        assertEquals("backup off with the copy's note only", ServerCopy.KEPT.stayed(), kept.stayed)

        val old = delete(Steps(on = false, old = OldCopies.LEFT_FOR_GOOD, link = MyLinkRemoval.NOT_CONFIRMED), linkMayStay = true).second!!
        assertEquals(ErrorMapper.OLD_COPY_STAYED + " " + ErrorMapper.MY_LINK_ALSO_STAYED, old.message)
        assertEquals(SecuredError.Kind.ENGINE, old.kind)
    }

    @Test
    fun aFailedResetWinsOverTheLinkNote() {
        val failed = SecuredError(SecuredError.Kind.STORAGE, ErrorMapper.RESET_INCOMPLETE)
        assertEquals(failed, delete(Steps(on = false, resetError = failed, link = MyLinkRemoval.NOT_CONFIRMED), linkMayStay = true).second)
    }

    @Test
    fun whatStayedInTwoSlots() {
        assertNull(Stayed(false, null).note())
        assertEquals(ServerCopy.UNREADABLE.stayed(), Stayed(false, ServerCopy.UNREADABLE.stayed()).note())
        assertEquals(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.MY_LINK_STAYED), Stayed(true, null).note())
        val both = Stayed(true, ServerCopy.UNREADABLE.stayed()).note()!!
        assertEquals(ErrorMapper.SERVER_COPY_UNREACHABLE + " " + ErrorMapper.MY_LINK_ALSO_STAYED, both.message)
        assertTrue(both.message.endsWith("."))
    }

    @Test
    fun withBackupOnTheServerCopyGoesFirst() {
        val s = Steps(on = true)
        val (calls, error) = delete(s)
        assertEquals(listOf("old_copies", "server", "backup_off", "reset"), s.log)
        assertEquals(1, calls)
        assertNull(error)
        assertNull(s.stayed)
    }

    @Test
    fun aServerFailureDeletesNothing() {
        for (failure in listOf(ServerCopy.FAILED, ServerCopy.FAILED_QUEUED)) {
            val s = Steps(on = true, copy = failure)
            val (calls, error) = delete(s)
            assertEquals("nothing after the server step ran", listOf("old_copies", "server"), s.log)
            assertEquals(1, calls)
            assertEquals(SecuredError.Kind.NETWORK, error!!.kind)
            assertEquals(ErrorMapper.DELETE_SERVER_COPY_FAILED, error.message)
        }
        val s = Steps(on = true, copy = ServerCopy.NOT_CONFIGURED)
        assertEquals(ErrorMapper.BACKUP_NOT_CONFIGURED, delete(s).second!!.message)
        assertEquals(listOf("old_copies", "server"), s.log)
    }

    @Test
    fun withBackupOffItIsTheReset() {
        val s = Steps(on = false)
        val (calls, error) = delete(s)
        assertEquals(listOf("old_copies", "reset"), s.log)
        assertEquals(1, calls)
        assertNull(error)
    }

    @Test
    fun aCopyThisPhoneCantDeleteDoesntStopItButIsSaid() {
        for ((copy, kind) in listOf(ServerCopy.KEPT to SecuredError.Kind.NOT_ALLOWED, ServerCopy.UNREADABLE to SecuredError.Kind.ENGINE)) {
            val s = Steps(on = true, copy = copy)
            val (_, error) = delete(s)
            assertEquals(listOf("old_copies", "server", "backup_off", "reset"), s.log)
            assertEquals(kind, error!!.kind)
            assertEquals(copy.stayed(), error)
            assertEquals(copy.stayed(), s.stayed)
        }
        assertNull(delete(Steps(on = true, copy = ServerCopy.NONE)).second)
    }

    @Test
    fun anOldCopyThatCantGoYetDeletesNothing() {
        for (on in listOf(true, false)) {
            val s = Steps(on = on, old = OldCopies.LEFT_FOR_NOW)
            val (calls, error) = delete(s)
            assertEquals("only the old copies were tried", listOf("old_copies"), s.log)
            assertEquals(1, calls)
            assertEquals(SecuredError.Kind.NETWORK, error!!.kind)
            assertEquals(ErrorMapper.DELETE_SERVER_COPY_FAILED, error.message)
        }
    }

    @Test
    fun aKeystoreFailureThatMayPassDeletesNothing() {
        // D5: the backup key is there but can't be read just now. Not the network: its own sentence, and a retry can work.
        val current = Steps(on = true, copy = ServerCopy.KEY_BUSY)
        val (calls, error) = delete(current)
        assertEquals("nothing after the server step ran", listOf("old_copies", "server"), current.log)
        assertEquals(1, calls)
        assertEquals(ErrorMapper.keystoreBusy(), error)
        val old = Steps(on = true, old = OldCopies.KEY_BUSY)
        assertEquals(ErrorMapper.keystoreBusy(), delete(old).second)
        assertEquals("only the old copies were looked at", listOf("old_copies"), old.log)
    }

    @Test
    fun anOldCopyNoServerCanReachDoesntStopItButIsSaid() {
        val s = Steps(on = false, old = OldCopies.LEFT_FOR_GOOD)
        val (_, error) = delete(s)
        assertEquals(listOf("old_copies", "reset"), s.log)
        assertEquals(ErrorMapper.OLD_COPY_STAYED, error!!.message)
        // The current copy's own note wins when there is one; the old one stands when the current copy went.
        assertEquals(ServerCopy.KEPT.stayed(), delete(Steps(on = true, copy = ServerCopy.KEPT, old = OldCopies.LEFT_FOR_GOOD)).second)
        assertEquals(ErrorMapper.OLD_COPY_STAYED, delete(Steps(on = true, old = OldCopies.LEFT_FOR_GOOD)).second!!.message)
    }

    @Test
    fun aFailedResetIsTheAnswer() {
        val failed = SecuredError(SecuredError.Kind.STORAGE, ErrorMapper.RESET_INCOMPLETE)
        assertEquals(failed, delete(Steps(on = true, resetError = failed)).second)
        // It wins over a note about the server copy: the phone isn't clean.
        assertEquals(failed, delete(Steps(on = true, copy = ServerCopy.KEPT, resetError = failed)).second)
    }

    @Test
    fun whatStayedOnTheServer() {
        assertEquals(ErrorMapper.SERVER_COPY_KEPT, ServerCopy.KEPT.stayed()!!.message)
        assertEquals(ErrorMapper.SERVER_COPY_UNREACHABLE, ServerCopy.UNREADABLE.stayed()!!.message)
        assertEquals(ErrorMapper.SERVER_COPY_NOT_DELETED, ServerCopy.FAILED_QUEUED.stayed()!!.message)
        for (c in listOf(ServerCopy.NONE, ServerCopy.DELETED, ServerCopy.FAILED, ServerCopy.KEY_BUSY, ServerCopy.NOT_CONFIGURED)) assertNull(c.stayed())
    }
}
