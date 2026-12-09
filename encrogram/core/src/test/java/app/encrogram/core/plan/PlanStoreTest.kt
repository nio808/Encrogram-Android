package app.encrogram.core.plan

import app.encrogram.core.internal.DbKeyStore
import app.encrogram.core.internal.jsonKeys
import app.encrogram.core.wipe.WipeLatch
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class PlanStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val signer = TestSigner()
    private val verifier = GrantVerifier(signer.keys)
    private val device = Fx.device()
    private val record = Fx.record(signer, device, fetchedAt = Fx.T0 + 5, clock = Fx.T0 + 7, clockElapsed = Fx.UPTIME + 9)

    private fun file() = File(tmp.root, "${PlanService.DIR}/${PlanService.FILE}")

    private fun store(box: PlanTestBox = PlanTestBox()) = PlanStore(file(), box)

    private fun found(load: PlanStore.Load): PlanRecord = (load as PlanStore.Load.Found).record

    // ---- the store ----

    @Test
    fun aSavedRecordReadsBackEqualThroughTheBoxAndLeavesNoTempFile() {
        val box = PlanTestBox()
        val s = store(box)
        assertTrue(s.save(record))
        assertTrue(file().isFile)
        assertEquals("went through the box", PlanTestBox.MARK, file().readBytes()[0])
        assertEquals(record, found(s.load(verifier)))
        assertFalse(File(file().parentFile, "${PlanService.FILE}.tmp").exists())
        assertEquals(listOf(PlanService.FILE), file().parentFile!!.list()!!.toList())
    }

    @Test
    fun aPhoneWithNoPlanFileNeverTouchesTheBox() {
        val box = PlanTestBox()
        assertSame(PlanStore.Load.Absent, store(box).load(verifier))
        assertEquals(0, box.opens.get())
    }

    @Test
    fun aFileNotInTheBoxFormatIsLostAndRemoved() {
        file().parentFile!!.mkdirs()
        file().writeBytes(byteArrayOf(1, 2, 3))
        assertSame(PlanStore.Load.Lost, store().load(verifier))
        assertFalse(file().exists())
    }

    @Test
    fun aFileThatOpensButIsNotARecordIsLostAndRemoved() {
        file().parentFile!!.mkdirs()
        for (content in listOf("not json", "{}", "[]", "")) {
            file().writeBytes(byteArrayOf(PlanTestBox.MARK) + content.toByteArray())
            assertSame(content, PlanStore.Load.Lost, store().load(verifier))
            assertFalse(file().exists())
        }
    }

    @Test
    fun aKeystoreKeyThatIsGoneMakesTheRecordLostAndRemovedNeverACrash() {
        assertTrue(store().save(record))
        for (gone in listOf(IllegalStateException("key_missing"), IllegalArgumentException("format"), AEADBadTagException("tag"))) {
            assertTrue(store().save(record))
            val box = PlanTestBox().apply { openFailure = gone }
            assertSame(gone.javaClass.simpleName, PlanStore.Load.Lost, store(box).load(verifier))
            assertFalse(file().exists())
        }
    }

    @Test
    fun aKeystoreFailureThatMayPassIsBusyAndKeepsTheFile() {
        assertTrue(store().save(record))
        val before = file().readBytes()
        val box = PlanTestBox().apply { openFailure = RuntimeException("keystore restarting") }
        assertSame(PlanStore.Load.Busy, store(box).load(verifier))
        assertArrayEquals(before, file().readBytes())

        box.openFailure = null
        assertEquals(record, found(store(box).load(verifier)))
    }

    @Test
    fun aRecordWhoseGrantNoLongerPassesTheVerifierIsStaleAndKeptWithItsCodeAndToken() {
        assertTrue(store().save(record))
        val before = file().readBytes()
        val laterBuild = GrantVerifier(TestSigner("k2").keys)
        val stale = store().load(laterBuild) as PlanStore.Load.Stale
        assertEquals(Fx.CODE, stale.code)
        assertArrayEquals(device, stale.device)
        assertArrayEquals("the file stays exactly as it was", before, file().readBytes())
        assertEquals("PlanStore.Load.Stale", stale.toString())
        // The build that knows the key still reads it whole.
        assertEquals(record, found(store().load(verifier)))
    }

    @Test
    fun aSealFailureWritesNothingAndKeepsTheOldFile() {
        assertTrue(store().save(record))
        val box = PlanTestBox().apply { sealFailure = IllegalStateException("no key") }
        assertFalse(store(box).save(record.withClock(PlanClock.Mark(Fx.EXP, Fx.UPTIME))))
        assertEquals(record, found(store().load(verifier)))
    }

    @Test
    fun aSaveReplacesTheOldRecordAndMakesTheFolderWhenMissing() {
        assertFalse(file().parentFile!!.exists())
        assertTrue(store().save(record))
        assertTrue(store().save(record.withClock(PlanClock.Mark(Fx.EXP, Fx.UPTIME + 1))))
        val back = found(store().load(verifier))
        assertEquals(Fx.EXP, back.clockMs)
        assertEquals(Fx.UPTIME + 1, back.clockElapsedMs)
    }

    @Test
    fun removeDeletesTheFileAndIsFineWhenThereIsNone() {
        assertSame(PlanStore.Removal.DELETED, store().remove())
        assertTrue(store().save(record))
        assertSame(PlanStore.Removal.DELETED, store().remove())
        assertFalse(file().exists())
        assertSame(PlanStore.Load.Absent, store().load(verifier))
    }

    @Test
    fun removeNeverWritesTheFileWhenTheDeleteWorksEvenWhenTheFileItselfIsReadOnly() {
        assertTrue(store().save(record))
        // A read-only file in a writable folder: deleting works, emptying in place would not. Only the delete is tried.
        file().setWritable(false)
        assertSame(PlanStore.Removal.DELETED, store().remove())
        assertFalse(file().exists())
        assertTrue("nothing written back: the folder is empty", file().parentFile!!.list()!!.isEmpty())
    }

    @Test
    fun aFileThatCannotBeDeletedIsEmptiedInPlaceAndReadsAsNoPlanWithoutTheBox() {
        assertTrue(store().save(record))
        val dir = file().parentFile!!
        dir.setWritable(false)
        try {
            assumeFalse("this user deletes from a read-only folder anyway (root)", dir.canWrite())
            assertSame(PlanStore.Removal.WIPED, store().remove())
            assertTrue(file().isFile)
            assertEquals("nothing left of the record", 0L, file().length())

            val box = PlanTestBox()
            assertSame(PlanStore.Load.Wiped, store(box).load(verifier))
            assertEquals("the Keystore is never asked about an empty file", 0, box.opens.get())
            assertTrue("still can't be deleted: it stays, empty", file().isFile)
            assertSame("and still reads as no plan", PlanStore.Load.Wiped, store(box).load(verifier))
        } finally {
            dir.setWritable(true)
        }
        assertSame(PlanStore.Load.Wiped, store().load(verifier))
        assertFalse("deleted once it can be", file().exists())
        assertSame(PlanStore.Load.Absent, store().load(verifier))
    }

    @Test
    fun aFileThatCanBeNeitherDeletedNorEmptiedIsKeptAsItWas() {
        assertTrue(store().save(record))
        val before = file().readBytes()
        val dir = file().parentFile!!
        file().setWritable(false)
        dir.setWritable(false)
        try {
            assumeFalse("this user writes to read-only files anyway (root)", dir.canWrite() || file().canWrite())
            assertSame(PlanStore.Removal.KEPT, store().remove())
            assertArrayEquals(before, file().readBytes())
        } finally {
            dir.setWritable(true)
            file().setWritable(true)
        }
        assertEquals(record, found(store().load(verifier)))
    }

    // ---- the record ----

    @Test
    fun theStoredFormHasExactlyItsKnownFieldsAndNullForNoFileRelayPassword() {
        val o = JSONObject(String(record.encode(), Charsets.UTF_8))
        assertEquals(setOf("f", "code", "device", "grant", "sig", "kid", "smp", "xftp", "fetchedAt", "clock", "clockElapsed", "ended"), jsonKeys(o))
        assertEquals(PlanRecord.FORMAT, o.get("f"))
        assertEquals(Fx.CODE, o.get("code"))
        assertEquals(Fx.url(device), o.get("device"))
        assertEquals(Fx.XFTP, o.get("xftp"))
        assertEquals(false, o.get("ended"))

        val noXftp = Fx.record(signer, device, xftp = null)
        assertSame(JSONObject.NULL, JSONObject(String(noXftp.encode(), Charsets.UTF_8)).get("xftp"))
        assertEquals(noXftp, PlanRecord.decode(noXftp.encode(), verifier))
        assertNull(PlanRecord.decode(noXftp.encode(), verifier)!!.xftpPassword)
    }

    @Test
    fun decodingReadsBackEveryFieldAndIgnoresUnknownOnes() {
        val ended = record.markedEnded()
        val o = JSONObject(String(ended.encode(), Charsets.UTF_8)).put("later", JSONObject().put("x", 1))
        val back = PlanRecord.decode(o.toString().toByteArray(), verifier)!!
        assertEquals(ended, back)
        assertTrue(back.endedByServer)
        assertEquals(Fx.T0 + 5, back.fetchedAtMs)
        assertEquals(Fx.T0 + 7, back.clockMs)
        assertEquals(Fx.UPTIME + 9, back.clockElapsedMs)
        assertEquals(PlanClock.Mark(Fx.T0 + 7, Fx.UPTIME + 9), back.clockMark)
        assertEquals(Fx.EXP, back.grant.expMs)
        assertEquals(Fx.tag(device), back.deviceTag)
    }

    @Test
    fun aStoredFormThatIsOffInAnyFieldIsNoRecord() {
        val base = String(record.encode(), Charsets.UTF_8)
        // Not our record at all: the first step already refuses it (the store calls it Lost and removes the file).
        val notOurs: List<(JSONObject) -> Unit> = listOf(
            { it.put("f", 2) },
            { it.put("f", "1") },
            { it.remove("f") },
            { it.put("code", "encro-7k2m9-abcde-fghjk") },
            { it.put("code", "ENCRO-7K2M9") },
            { it.remove("code") },
            { it.put("device", Fx.url(ByteArray(31))) },
            { it.put("device", Fx.url(device) + "=") },
            { it.remove("grant") },
            { it.put("kid", "") },
            { it.put("fetchedAt", "1") },
            { it.remove("clock") },
            { it.remove("clockElapsed") },
            { it.put("clockElapsed", "1") },
            { it.put("clockElapsed", -1) },
            { it.put("ended", "false") },
        )
        // Read exactly, but the grant and its passwords fail the verifier: no record, yet the code and token are kept
        // (the store calls it Stale and keeps the file).
        val failsTheVerifier: List<(JSONObject) -> Unit> = listOf(
            { it.put("sig", Fx.url(byteArrayOf(1, 2, 3))) },
            { it.put("kid", "k9") },
            { it.put("smp", "bad:password") },
            { it.remove("smp") },
            { it.put("xftp", 5) },
            { it.put("device", Fx.url(Fx.device(fill = 9))) },
        )
        for ((i, edit) in notOurs.withIndex()) {
            val bytes = JSONObject(base).also(edit).toString().toByteArray()
            assertNull("not ours $i", PlanRecord.read(bytes))
            assertNull("not ours $i", PlanRecord.decode(bytes, verifier))
        }
        for ((i, edit) in failsTheVerifier.withIndex()) {
            val bytes = JSONObject(base).also(edit).toString().toByteArray()
            val stored = PlanRecord.read(bytes)
            assertNotNull("verifier $i", stored)
            assertEquals("verifier $i", Fx.CODE, stored!!.code)
            assertNull("verifier $i", stored.verify(verifier))
            assertNull("verifier $i", PlanRecord.decode(bytes, verifier))
        }
        assertNull(PlanRecord.read(byteArrayOf(0xFF.toByte(), 0xFE.toByte())))
        assertNull(PlanRecord.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()), verifier))
    }

    @Test
    fun theStoreKeepsOnlyAFileThatReadsExactlyWhenItsGrantFails() {
        assertTrue(store().save(record))
        val base = String(record.encode(), Charsets.UTF_8)
        // A wrong format number: not ours, so the file goes.
        file().writeBytes(byteArrayOf(PlanTestBox.MARK) + JSONObject(base).put("f", 2).toString().toByteArray())
        assertSame(PlanStore.Load.Lost, store().load(verifier))
        assertFalse(file().exists())
        // An unknown key id: read exactly, so the file stays.
        file().parentFile!!.mkdirs()
        file().writeBytes(byteArrayOf(PlanTestBox.MARK) + JSONObject(base).put("kid", "k9").toString().toByteArray())
        assertTrue(store().load(verifier) is PlanStore.Load.Stale)
        assertTrue(file().isFile)
    }

    @Test
    fun aRecordCopiesItsBytesInAndOut() {
        val dev = Fx.device()
        val r = Fx.record(signer, dev)
        dev.fill(0)
        assertArrayEquals(Fx.device(), r.device)
        r.device.fill(0)
        r.grantBytes.fill(0)
        r.sig.fill(0)
        assertArrayEquals(Fx.device(), r.device)
        assertEquals(r, PlanRecord.decode(r.encode(), verifier))
    }

    @Test
    fun withClockAndMarkedEndedChangeOnlyTheirOwnFields() {
        val later = record.withClock(PlanClock.Mark(Fx.EXP, Fx.UPTIME + 99))
        assertEquals(Fx.EXP, later.clockMs)
        assertEquals(Fx.UPTIME + 99, later.clockElapsedMs)
        assertEquals(record.fetchedAtMs, later.fetchedAtMs)
        assertFalse(later.endedByServer)
        assertNotEquals(record, later)
        assertNotEquals("the elapsed part counts too", record, record.withClock(PlanClock.Mark(record.clockMs, 0)))
        assertEquals(record, later.withClock(record.clockMark))

        val ended = record.markedEnded()
        assertTrue(ended.endedByServer)
        assertEquals(record.clockMark, ended.clockMark)
        assertTrue(ended.isFor(Fx.CODE, device))
        assertFalse(ended.isFor(Fx.CODE2, device))
        assertFalse(ended.isFor(Fx.CODE, Fx.device(fill = 9)))
    }

    @Test
    fun theDeviceTagIsTheFirstSixteenHexCharactersOfTheTokensSha256() {
        val zeros = ByteArray(32)
        // SHA-256 of 32 zero bytes is 66687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902a591d0d5f2925.
        assertEquals("66687aadf862bd77", PlanRecord.deviceTag(zeros))
        assertEquals(16, Fx.tag(device).length)
    }

    @Test
    fun nothingInTheStorePrintsTheCodeTheTokenOrAPassword() {
        val printed = listOf(
            record.toString(), store().toString(), PlanStore.Load.Found(record).toString(),
            PlanStore.Load.Stale(Fx.CODE, device).toString(), PlanRecord.read(record.encode()).toString(),
        )
        for (p in printed) {
            assertFalse(p, p.contains(Fx.CODE) || p.contains(Fx.SMP) || p.contains(Fx.XFTP) || p.contains(Fx.url(device)))
        }
    }

    // ---- the Keystore box, with a software key in place of the Keystore ----

    private val softKey: SecretKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    @Test
    fun theKeystoreBoxSealsWithAesGcmAndOpensWhatItSealed() {
        val box = PlanKeystoreBox({ alias -> softKey.takeIf { alias == PlanKeystoreBox.ALIAS } }, { fail("no pause needed") })
        val plain = record.encode()
        val sealed = box.seal(plain)
        assertEquals("format byte", 1.toByte(), sealed[0])
        assertEquals(1 + 12 + plain.size + 16, sealed.size)
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains(Fx.CODE))
        assertArrayEquals(plain, box.open(sealed))
        assertFalse("a fresh IV each time", sealed.contentEquals(box.seal(plain)))

        val s = PlanStore(file(), box)
        assertTrue(s.save(record))
        assertEquals(record, found(s.load(verifier)))
    }

    @Test
    fun theKeystoreBoxRefusesBytesNotInItsFormatAsIllegalArgument() {
        val box = PlanKeystoreBox({ softKey }, { })
        for (bad in listOf(ByteArray(0), ByteArray(28), byteArrayOf(2) + ByteArray(40))) {
            try {
                box.open(bad)
                fail("opened ${bad.size} bytes")
            } catch (e: IllegalArgumentException) {
                assertEquals("format", e.message)
            }
        }
    }

    @Test
    fun aMissingKeyIsTriedAgainAfterEachPauseBeforeItCountsAsGoneForGood() {
        val sealed = PlanKeystoreBox({ softKey }, { }).seal(byteArrayOf(1, 2, 3))
        val pauses = CopyOnWriteArrayList<Long>()
        var lookups = 0
        val box = PlanKeystoreBox({ lookups++; null }, { pauses.add(it) })
        try {
            box.open(sealed)
            fail("opened without a key")
        } catch (e: IllegalStateException) {
            assertEquals("key_missing", e.message)
        }
        assertEquals(DbKeyStore.RETRY_PAUSES_MS.toList(), pauses)
        assertEquals(DbKeyStore.RETRY_PAUSES_MS.size + 1, lookups)
    }

    @Test
    fun aKeyThatComesBackDuringTheRetriesOpensTheRecord() {
        val sealed = PlanKeystoreBox({ softKey }, { }).seal(byteArrayOf(1, 2, 3))
        var lookups = 0
        val box = PlanKeystoreBox({ if (++lookups < 3) null else softKey }, { })
        assertArrayEquals(byteArrayOf(1, 2, 3), box.open(sealed))
    }

    @Test
    fun aKeyMissingForAMomentWhileSealingIsLookedUpAgainNeverReplaced() {
        // Through the seam a key is never made ("no test key"), so a seal that works used the key that came back.
        val pauses = CopyOnWriteArrayList<Long>()
        var lookups = 0
        // Seen once (lookup 1), then missing for two lookups (a Keystore restart), then back.
        val box = PlanKeystoreBox({ if (++lookups in 2..3) null else softKey }, { pauses.add(it) })
        box.seal(byteArrayOf(9))
        assertEquals(1, lookups)
        val sealed = box.seal(byteArrayOf(1, 2, 3))
        assertEquals(4, lookups)
        assertEquals(DbKeyStore.RETRY_PAUSES_MS.take(2), pauses)
        assertArrayEquals("sealed with the key that was there all along", byteArrayOf(1, 2, 3), PlanKeystoreBox({ softKey }, { }).open(sealed))
    }

    @Test
    fun aBoxThatSawTheKeyMakesANewOneOnlyAfterEveryRetryFoundNone() {
        val pauses = CopyOnWriteArrayList<Long>()
        var lookups = 0
        val box = PlanKeystoreBox({ if (++lookups == 1) softKey else null }, { pauses.add(it) })
        box.seal(byteArrayOf(9))
        try {
            box.seal(byteArrayOf(1, 2, 3))
            fail("sealed without a key")
        } catch (e: IllegalStateException) {
            assertEquals("got as far as making a key", "no test key", e.message)
        }
        assertEquals(1 + DbKeyStore.RETRY_PAUSES_MS.size + 1, lookups)
        assertEquals(DbKeyStore.RETRY_PAUSES_MS.toList(), pauses)
    }

    @Test
    fun aBoxThatNeverSawAKeyMakesOneAtOnceSoAFirstActivationDoesNotWait() {
        var lookups = 0
        val box = PlanKeystoreBox({ lookups++; null }, { fail("no pause on a first seal") })
        try {
            box.seal(byteArrayOf(1, 2, 3))
            fail("sealed without a key")
        } catch (e: IllegalStateException) {
            assertEquals("got as far as making a key", "no test key", e.message)
        }
        assertEquals(1, lookups)
    }

    @Test
    fun aRecordSealedUnderAKeyThatChangedIsLostThroughTheStore() {
        val first = PlanKeystoreBox({ softKey }, { })
        assertTrue(PlanStore(file(), first).save(record))
        val otherKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        assertSame(PlanStore.Load.Lost, PlanStore(file(), PlanKeystoreBox({ otherKey }, { })).load(verifier))
        assertFalse(file().exists())
        assertEquals("PlanKeystoreBox", first.toString())
    }

    // ---- "Erase Secured on this phone": the latch ----

    @Test
    fun whileAWipeRunsASaveSealsAndWritesNothingAndARemoveStillWorks() {
        assertTrue(store().save(record))
        val before = file().readBytes()
        val box = PlanTestBox()
        WipeLatch.close()
        try {
            assertFalse(store(box).save(record.withClock(PlanClock.Mark(Fx.EXP, Fx.UPTIME))))
            assertEquals("nothing sealed: no Keystore key asked for or made", 0, box.seals.get())
            assertArrayEquals(before, file().readBytes())
            assertFalse(File(file().parentFile, "${PlanService.FILE}.tmp").exists())
            assertSame("taking a plan off the phone is never refused", PlanStore.Removal.DELETED, store().remove())
        } finally {
            WipeLatch.open()
        }
        assertTrue("open again: saves as before", store(box).save(record))
    }

    @Test
    fun theKeystoreBoxNeitherLooksUpNorMakesAKeyWhileAWipeRuns() {
        var lookups = 0
        val box = PlanKeystoreBox({ lookups++; null }, { fail("no pause while wiping") })
        WipeLatch.close()
        try {
            box.seal(byteArrayOf(1, 2, 3))
            fail("sealed while wiping")
        } catch (e: IllegalStateException) {
            assertEquals(PlanKeystoreBox.WIPING, e.message)
        } finally {
            WipeLatch.open()
        }
        assertEquals(0, lookups)
    }
}
