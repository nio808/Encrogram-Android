package app.encrogram.core.internal

import app.encrogram.core.api.SecuredError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** "Delete Secured profile" (P11): the server copy first, nothing touched when that fails, then backup off and the reset. */
class SecuredDeleteTest {

    private class Steps(
        private val on: Boolean,
        private val copy: ServerCopy = ServerCopy.DELETED,
        private val resetError: SecuredError? = null,
        private val link: MyLinkRemoval = MyLinkRemoval.NONE,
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
        override fun retryOldDeletes() {
            log.add("old_copies")
        }
        override fun reset(done: (SecuredError?) -> Unit) {
            log.add("reset")
            done(resetError)
        }
    }

    private fun delete(steps: Steps): Pair<Int, SecuredError?> {
        var calls = 0
        var result: SecuredError? = null
        SecuredDelete(steps).run { calls++; result = it }
        return calls to result
    }

    @Test
    fun thePersonalLinkGoesBeforeAnything() {
        val s = Steps(on = true, link = MyLinkRemoval.DELETED)
        val (_, error) = delete(s)
        assertEquals(listOf("link", "server", "backup_off", "old_copies", "reset"), s.log)
        assertNull(error)
    }

    @Test
    fun aLinkThatCantBeRemovedDeletesNothing() {
        val s = Steps(on = true, link = MyLinkRemoval.FAILED)
        val (calls, error) = delete(s)
        assertEquals("only the link step ran", listOf("link"), s.log)
        assertEquals(1, calls)
        assertEquals(SecuredError.Kind.NETWORK, error!!.kind)
        assertEquals(ErrorMapper.DELETE_MY_LINK_FAILED, error.message)
    }

    @Test
    fun withBackupOnTheServerCopyGoesFirst() {
        val s = Steps(on = true)
        val (calls, error) = delete(s)
        assertEquals(listOf("server", "backup_off", "old_copies", "reset"), s.log)
        assertEquals(1, calls)
        assertNull(error)
        assertNull(s.stayed)
    }

    @Test
    fun aServerFailureDeletesNothing() {
        for (failure in listOf(ServerCopy.FAILED, ServerCopy.FAILED_QUEUED)) {
            val s = Steps(on = true, copy = failure)
            val (calls, error) = delete(s)
            assertEquals("only the server step ran", listOf("server"), s.log)
            assertEquals(1, calls)
            assertEquals(SecuredError.Kind.NETWORK, error!!.kind)
            assertEquals(ErrorMapper.DELETE_SERVER_COPY_FAILED, error.message)
        }
        val s = Steps(on = true, copy = ServerCopy.NOT_CONFIGURED)
        assertEquals(ErrorMapper.BACKUP_NOT_CONFIGURED, delete(s).second!!.message)
        assertEquals(listOf("server"), s.log)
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
            assertEquals(listOf("server", "backup_off", "old_copies", "reset"), s.log)
            assertEquals(kind, error!!.kind)
            assertEquals(copy.stayed(), error)
            assertEquals(copy.stayed(), s.stayed)
        }
        assertNull(delete(Steps(on = true, copy = ServerCopy.NONE)).second)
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
        for (c in listOf(ServerCopy.NONE, ServerCopy.DELETED, ServerCopy.FAILED, ServerCopy.NOT_CONFIGURED)) assertNull(c.stayed())
    }
}
