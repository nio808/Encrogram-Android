package app.encrogram.core.background

import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.TestContext
import app.encrogram.core.wipe.WipeLatch
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** H11: "background on" goes to disk only when it changes; the reset's folder delete is followed by [BackgroundState.forget]. */
class BackgroundStateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private val flag get() = File(dir, "encrogram-secured/background_on")

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder("nobackup")
        BackgroundState.forget()
    }

    @After
    fun tearDown() = BackgroundState.forget()

    @Test
    fun repeatedCallsWithTheSameValueSkipTheDisk() {
        val context = TestContext(dir)
        assertFalse(BackgroundState.isEnabled(context))
        BackgroundState.setEnabled(context, true)
        assertTrue(flag.isFile)
        assertTrue(BackgroundState.isEnabled(context))

        // Removed behind the object's back: the same value again doesn't look at the disk, nor does isEnabled.
        assertTrue(flag.delete())
        BackgroundState.setEnabled(context, true)
        assertFalse(flag.isFile)
        assertTrue(BackgroundState.isEnabled(context))

        // A change still writes.
        BackgroundState.setEnabled(context, false)
        BackgroundState.setEnabled(context, true)
        assertTrue(flag.isFile)
        BackgroundState.setEnabled(context, false)
        assertFalse(flag.isFile)
        assertFalse(BackgroundState.isEnabled(context))
    }

    @Test
    fun afterAResetTheNextCallGoesToTheDiskAgain() {
        val context = TestContext(dir)
        BackgroundState.setEnabled(context, true)
        // What "Reset Secured" does: the whole folder goes, then the in-memory copy.
        assertTrue(File(dir, "encrogram-secured").deleteRecursively())
        BackgroundState.forget()
        assertFalse(BackgroundState.isEnabled(context))
        BackgroundState.setEnabled(context, true)
        assertTrue(flag.isFile)
    }

    @Test
    fun theFirstReadComesFromTheDisk() {
        assertTrue(File(dir, "encrogram-secured").mkdirs())
        assertTrue(flag.createNewFile())
        assertTrue(BackgroundState.isEnabled(TestContext(dir)))
    }

    @Test
    fun whileAWipeRunsNeitherTheFlagNorANewTapTokenIsWritten() {
        val context = TestContext(dir)
        WipeLatch.close()
        try {
            BackgroundState.setEnabled(context, true)
            SecuredBackground.start(context)
            BackgroundState.openToken(context)
            assertFalse(File(dir, "encrogram-secured").exists())
            assertFalse("nothing kept in memory either", BackgroundState.isEnabled(context))
        } finally {
            WipeLatch.open()
        }
        BackgroundState.setEnabled(context, true)
        assertTrue("open again: written as before", flag.isFile)
    }

    @Test
    fun theServiceStopsAtAnyStateCallAfterAWipeBeganEvenOnceTheLatchIsOpenAgain() {
        val atStart = SecuredBackground.wipeCount()
        assertFalse(SecuredService.stopsForWipe(atStart, SecuredBackground.wipeCount(), latchClosed = false))
        assertTrue(SecuredService.stopsForWipe(atStart, SecuredBackground.wipeCount(), latchClosed = true))
        SecuredBackground.wipeStarted()
        assertTrue("a short wipe already opened the latch again", SecuredService.stopsForWipe(atStart, SecuredBackground.wipeCount(), latchClosed = false))
        val later = SecuredBackground.wipeCount()
        assertFalse("a service started after the wipe runs as before", SecuredService.stopsForWipe(later, SecuredBackground.wipeCount(), latchClosed = false))
    }
}
