package app.encrogram.core.names

import app.encrogram.core.internal.SecuredLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The requested label and its "seen active" flag in one file ([RequestedNameStore]). */
class RequestedNameStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var file: File
    private lateinit var store: RequestedNameStore

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        file = File(tmp.newFolder("encrogram-secured"), "requested_name")
        store = RequestedNameStore(file)
    }

    @Test
    fun aNewRequestIsNotSeenActive() {
        assertNull(store.get())
        assertTrue(store.set("alice"))
        assertEquals(RequestedNameStore.Entry("alice", seenActive = false), store.get())
        assertEquals("a label alone, as before the flag existed", "alice", file.readText())
    }

    @Test
    fun seenActiveIsKeptWithTheLabelAndResetByANewRequest() {
        store.set("alice")
        assertTrue(store.markSeenActive("alice"))
        assertEquals(RequestedNameStore.Entry("alice", seenActive = true), store.get())
        assertTrue("marking twice is fine", store.markSeenActive("alice"))
        // Asking again, for this label or another, starts over.
        store.set("alice")
        assertFalse(store.get()!!.seenActive)
        store.markSeenActive("alice")
        store.set("bob")
        assertEquals(RequestedNameStore.Entry("bob", seenActive = false), store.get())
    }

    @Test
    fun changesApplyOnlyToTheLabelStillStored() {
        store.set("bob")
        assertFalse(store.markSeenActive("alice"))
        assertFalse(store.forget("alice"))
        assertEquals(RequestedNameStore.Entry("bob", seenActive = false), store.get())
        assertTrue(store.forget("bob"))
        assertFalse(file.exists())
        assertFalse("nothing stored: nothing to mark, and no file written", store.markSeenActive("bob"))
        assertFalse(file.exists())
    }

    @Test
    fun forgettingDeletesTheFlagToo() {
        store.set("alice")
        store.markSeenActive("alice")
        assertTrue(store.set(null))
        assertFalse(file.exists())
        assertNull(store.get())
    }

    @Test
    fun aDamagedFileReadsAsNone() {
        for (text in listOf("../../etc", "alice\nyes", "alice\nactive\nmore", "", "Alice")) {
            file.writeText(text)
            assertNull(text, store.get())
        }
        file.writeText("  alice \n active \n")
        assertEquals(RequestedNameStore.Entry("alice", seenActive = true), store.get())
    }

    @Test
    fun anEntryNeverPrintsItsLabel() {
        assertFalse(RequestedNameStore.Entry("alice", true).toString().contains("alice"))
    }
}
