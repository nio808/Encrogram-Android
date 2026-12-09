package app.encrogram.core.backup

import app.encrogram.core.backup.OwedEraseJob.Act
import app.encrogram.core.backup.OwedEraseJob.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.Adler32

/** F9: the system job's table ([OwedEraseJob]), row by row, and its id. */
class OwedEraseJobTest {

    @Test
    fun everyRowOfTheTable() {
        assertEquals(Act.NOTHING, OwedEraseJob.act(owes = false, job = Job.NONE))
        assertEquals("one left from before", Act.CANCEL, OwedEraseJob.act(owes = false, job = Job.WAITING))
        assertEquals("its end lets it go", Act.NOTHING, OwedEraseJob.act(owes = false, job = Job.RUNNING))
        assertEquals(Act.SCHEDULE, OwedEraseJob.act(owes = true, job = Job.NONE))
        assertEquals("never restarts its wait", Act.NOTHING, OwedEraseJob.act(owes = true, job = Job.WAITING))
        assertEquals("its end asks again", Act.NOTHING, OwedEraseJob.act(owes = true, job = Job.RUNNING))
    }

    @Test
    fun theJobRunsAgainExactlyWhileTheNoteOwes() {
        assertTrue(OwedEraseJob.reschedule(owes = true))
        assertFalse(OwedEraseJob.reschedule(owes = false))
    }

    @Test
    fun theIdMeetsNeitherTelegramsJobNorAnAdler32() {
        assertNotEquals("Telegram's KeepAliveJob", 1000, OwedEraseJob.JOB_ID)
        // Google's transport library uses (int) Adler32.getValue(): both 16-bit halves are below 65521.
        assertTrue((OwedEraseJob.JOB_ID and 0xFFFF) >= 65521)
        val sample = Adler32()
        for (i in 0 until 10_000) {
            sample.reset()
            sample.update(byteArrayOf(i.toByte(), (i shr 8).toByte(), 0x5A))
            assertTrue((sample.value.toInt() and 0xFFFF) < 65521)
        }
    }
}
