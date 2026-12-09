package app.encrogram.core.wipe

import app.encrogram.core.background.BackgroundState
import app.encrogram.core.backup.KeyVault
import app.encrogram.core.internal.DbKeyStore
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.SimplexSecuredEngine
import app.encrogram.core.internal.TestContext
import app.encrogram.core.lock.LockKeystoreBox
import app.encrogram.core.lock.LockService
import app.encrogram.core.plan.PlanKeystoreBox
import app.encrogram.core.plan.PlanService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** The one table of what Secured keeps on this phone, pinned to the stores' own names, and the two steps on it. */
class WipeTargetsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var disk: FakeDisk

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder("nobackup")
        disk = FakeDisk(dir)
    }

    @After
    fun tearDown() {
        WipeLatch.open()
        BackgroundState.forget()
    }

    @Test
    fun theTableNamesExactlyWhatTheStoresUse() {
        assertEquals(listOf(SimplexSecuredEngine.DATA_DIR, PlanService.DIR, WipeTargets.LOCK_DIR), WipeTargets.FOLDERS)
        assertEquals(listOf("encrogram-secured", "encrogram_plan", "encrogram_lock"), WipeTargets.FOLDERS)
        assertEquals(
            listOf(DbKeyStore.KEY_ALIAS, KeyVault.IDS_ALIAS, KeyVault.PHRASE_ALIAS, KeyVault.META_ALIAS, PlanKeystoreBox.ALIAS, WipeTargets.LOCK_ALIAS),
            WipeTargets.ALIASES,
        )
        assertEquals(
            listOf(
                "encrogram_secured_db_wrap", "encrogram_secured_backup_ids", "encrogram_secured_backup_phrase",
                "encrogram_secured_backup_meta", "encrogram_secured_plan", "encrogram_secured_lock",
            ),
            WipeTargets.ALIASES,
        )
        assertEquals(listOf(DbKeyStore.PREFS_NAME), WipeTargets.CORE_PREFS)
        assertEquals("encrogram_secured_keys", DbKeyStore.PREFS_NAME)
        // The lock's names: its own constants, and the shared context's literals.
        assertEquals(LockService.DIR, WipeTargets.LOCK_DIR)
        assertEquals(LockKeystoreBox.ALIAS, WipeTargets.LOCK_ALIAS)
        assertEquals("encrogram_lock", WipeTargets.LOCK_DIR)
        assertEquals("encrogram_secured_lock", WipeTargets.LOCK_ALIAS)
        // Every Secured preferences name passes the wall's prefix; the marker sits outside every folder.
        assertTrue((WipeTargets.CORE_PREFS + FakeDisk.UI_PREFS).all { it.startsWith(WipeTargets.PREFS_PREFIX) })
        assertEquals("encrogram-wipe.pending", WipeTargets.MARKER_FILE)
        assertFalse(WipeTargets.MARKER_FILE in WipeTargets.FOLDERS)
        // F7: the note of what an erase owes on our server sits beside the marker, in no row of the table.
        assertEquals("encrogram-erase.owed", WipeTargets.OWED_FILE)
        assertFalse(WipeTargets.OWED_FILE in WipeTargets.FOLDERS)
        assertFalse(WipeTargets.OWED_FILE == WipeTargets.MARKER_FILE)
        assertEquals(
            "the engine's backup folder, as the engine builds it",
            File(File(dir, SimplexSecuredEngine.DATA_DIR), SimplexSecuredEngine.BACKUP_DIR),
            WipeTargets.backupDir(disk),
        )
    }

    @Test
    fun neitherStepEverTouchesTheNoteOfWhatIsOwed() {
        disk.fillLikeAPhone()
        assertTrue(OwedErase.at(dir).note(listOf(ID_A)))
        val before = File(dir, WipeTargets.OWED_FILE).readBytes().toList()
        assertTrue(WipeTargets.destroyKeys(disk))
        assertTrue(WipeTargets.deleteFiles(disk, FakeDisk.UI_PREFS))
        assertTrue(disk.empty())
        assertEquals(before, File(dir, WipeTargets.OWED_FILE).readBytes().toList())
    }

    @Test
    fun theBackupIdsAreTheQueuedOnesThenTheCurrentOneReadWithoutAnEngine() {
        assertEquals("nothing stored", emptyList<String>(), WipeTargets.backupIds(disk).ids)
        assertTrue(WipeTargets.backupIds(disk).complete)

        disk.storeBackup(ID_C, queued = listOf(ID_A, ID_C, ID_B))
        val read = WipeTargets.backupIds(disk)
        assertEquals(listOf(ID_A, ID_B, ID_C), read.ids)
        assertTrue(read.complete)
        assertFalse("only reads", File(WipeTargets.backupDir(disk), "${KeyVault.IDS_FILE}.tmp").exists())
        assertFalse("never prints an id", read.toString().contains(ID_A))

        // Once the keys went, nothing can be read: too late (the wipe notes before its keys step).
        assertTrue(WipeTargets.destroyKeys(disk))
        val late = WipeTargets.backupIds(disk)
        assertEquals(emptyList<String>(), late.ids)
        assertFalse(late.complete)
    }

    @Test
    fun theBackgroundFlagLivesInTheEngineFolderTheTableNames() {
        BackgroundState.forget()
        BackgroundState.setEnabled(TestContext(dir), true)
        assertTrue(File(File(dir, SimplexSecuredEngine.DATA_DIR), "background_on").isFile)
    }

    @Test
    fun theKeysStepDestroysEveryAliasAndTheCorePreferencesOnly() {
        disk.fillLikeAPhone()
        assertTrue(WipeTargets.destroyKeys(disk))
        assertTrue(disk.aliases.isEmpty())
        assertFalse(DbKeyStore.PREFS_NAME in disk.prefs)
        assertTrue("the screens' preferences wait for the files step", "encrogram_secured_ui" in disk.prefs)
        assertTrue("files untouched", WipeTargets.FOLDERS.all { File(dir, it).isDirectory })
    }

    @Test
    fun aKeyThatWontGoIsReportedAndTheOthersStillGo() {
        disk.fillLikeAPhone()
        disk.aliasFails = PlanKeystoreBox.ALIAS
        assertFalse(WipeTargets.destroyKeys(disk))
        assertEquals(setOf(PlanKeystoreBox.ALIAS), disk.aliases.toSet())
        assertFalse(DbKeyStore.PREFS_NAME in disk.prefs)
    }

    @Test
    fun theFilesStepDeletesTheFoldersWithoutFollowingLinksThenThePreferencesThenTheKeysAgain() {
        disk.fillLikeAPhone()
        // Telegram's side of the same app folder, and links from ours into it.
        val telegram = FakeDisk.write(File(dir, "telegram/cache4.db"), "keep")
        Files.createSymbolicLink(File(dir, "encrogram-secured/tg").toPath(), telegram.parentFile!!.toPath())
        Files.createSymbolicLink(File(dir, "encrogram_plan/file").toPath(), telegram.toPath())
        val marker = FakeDisk.write(File(dir, WipeTargets.MARKER_FILE))
        disk.prefs["telegram_prefs"] = "keep"

        assertTrue(WipeTargets.deleteFiles(disk, FakeDisk.UI_PREFS + "telegram_prefs"))

        assertTrue(disk.empty())
        assertEquals("keep", telegram.readText())
        assertEquals(listOf("cache4.db"), telegram.parentFile!!.list()!!.toList())
        assertTrue("the marker is the machine's, never this step's", marker.isFile)
        assertEquals("a name that isn't ours is never deleted", "keep", disk.prefs["telegram_prefs"])
        assertFalse(disk.log.contains("prefs:telegram_prefs"))
        val lastUi = disk.log.indexOf("prefs:encrogram_secured_ui")
        assertTrue("the keys once more, after the files", disk.log.subList(lastUi, disk.log.size).containsAll(WipeTargets.ALIASES.map { "alias:$it" }))

        assertTrue("nothing there: already done", WipeTargets.deleteFiles(disk, FakeDisk.UI_PREFS))
    }

    /** Review rk1: a lock file deleted while other data stayed would read "no passcode" over what stayed. */
    @Test
    fun theLockFolderGoesLastAndOnlyOnceTheOtherFoldersWent() {
        disk.fillLikeAPhone()
        disk.folderFails = SimplexSecuredEngine.DATA_DIR
        assertFalse(WipeTargets.deleteFiles(disk, FakeDisk.UI_PREFS))
        assertTrue("kept: with its key gone it reads BROKEN, so what stayed is covered", File(dir, WipeTargets.LOCK_DIR).isDirectory)
        assertFalse("the others still went", File(dir, PlanService.DIR).exists())
        assertFalse(disk.log.contains("folder:${WipeTargets.LOCK_DIR}"))

        disk.folderFails = null
        disk.log.clear()
        assertTrue(WipeTargets.deleteFiles(disk, FakeDisk.UI_PREFS))
        assertTrue(disk.empty())
        val lock = disk.log.indexOf("folder:${WipeTargets.LOCK_DIR}")
        assertEquals("the last folder", "folder:${WipeTargets.LOCK_DIR}", disk.log.filter { it.startsWith("folder:") }.last())
        assertTrue("after the screens' preferences too", lock > disk.log.indexOf("prefs:encrogram_secured_ui"))
    }

    @Test
    fun aPreferencesFailureIsReportedNeverThrown() {
        disk.fillLikeAPhone()
        disk.prefsThrow = true
        assertFalse(WipeTargets.destroyKeys(disk))
        assertFalse(WipeTargets.deleteFiles(disk, FakeDisk.UI_PREFS))
        assertTrue("the folders went all the same", WipeTargets.FOLDERS.none { File(dir, it).exists() })
    }

    private companion object {
        val ID_A = "a".repeat(64)
        val ID_B = "0b".repeat(32)
        val ID_C = "c3".repeat(32)
    }
}
