package app.encrogram.core.lock

import app.encrogram.core.api.LockListener
import app.encrogram.core.api.LockStatus
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredLocks
import app.encrogram.core.api.WipeReach
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.internal.Answer
import app.encrogram.core.internal.CountingThread
import app.encrogram.core.internal.TestMain
import app.encrogram.core.plan.PlanClock
import app.encrogram.core.wipe.WipePart
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Values shared by the lock tests. Times are in December 2026, like the plan tests'. */
internal object Lx {
    const val T0 = 1_796_500_000_000L

    /** elapsedRealtime when a test starts: the phone has been up ten hours. */
    const val UPTIME = 10 * 3_600_000L
    const val SECOND = 1_000L
    const val MINUTE = 60_000L
    const val HOUR = 3_600_000L
    const val DAY = 86_400_000L

    /** Few rounds, so the tests stay fast; the stored count is what a check uses, whatever the build's default. */
    const val ITERATIONS = 1_000

    const val PASS = "2468"
    const val PASS2 = "13579"
    const val DURESS = "9999"
    const val GROUP_PASSWORD = "group-pass-1"
    const val GROUP = 42L
    const val GROUP2 = 43L
    const val LINK = "https://chat.example.com/g#p1.AAAABBBBCCCC"

    /** A check value for [code] with a predictable salt ([fill]). */
    fun check(code: String, fill: Int = 1): CodeCheck.Value =
        CodeCheck.make(code.toCharArray(), { b -> for (i in b.indices) b[i] = (i * 5 + fill).toByte() }, ITERATIONS)

    fun mark(trusted: Long = T0, elapsed: Long = UPTIME) = PlanClock.Mark(trusted, elapsed)
}

/**
 * A box that seals nothing (the JVM has no Android Keystore) but marks what it sealed with [MARK]. [openFailure] /
 * [sealFailure]: what open or seal throws, when set; [openGate]: a Keystore that holds open until the test counts it down
 * (at most [GATE_MAX_S]). [seals] counts every seal tried: every write of the record.
 */
internal class LockTestBox : BackupStore.Box {
    @Volatile var openFailure: Exception? = null
    @Volatile var sealFailure: Exception? = null
    @Volatile var openGate: CountDownLatch? = null
    val opens = AtomicInteger()
    val seals = AtomicInteger()

    override fun seal(plain: ByteArray): ByteArray {
        seals.incrementAndGet()
        sealFailure?.let { throw it }
        return byteArrayOf(MARK) + plain
    }

    override fun open(sealed: ByteArray): ByteArray {
        opens.incrementAndGet()
        openGate?.await(GATE_MAX_S, TimeUnit.SECONDS)
        openFailure?.let { throw it }
        if (sealed.isEmpty() || sealed[0] != MARK) throw IllegalArgumentException("format")
        return sealed.copyOfRange(1, sealed.size)
    }

    companion object {
        const val MARK: Byte = 0x4C
        const val GATE_MAX_S = 10L
    }
}

/**
 * [LockService]'s world in a test: the lock thread "test-lock", [main] ("test-main"), a plain [box], two clocks set by
 * hand: the wall clock [wall] (starts at [Lx.T0]) and elapsedRealtime [elapsed] (starts at [Lx.UPTIME]), predictable
 * salts, and recorders for what the lock hands the wipe ([parts]) and how often the duress code started one ([wipes]);
 * [wipeInstalled] false is a build with no wipe; [wipeRunning] is the installed wipe's `wiping()`. [dir] stands for
 * `noBackupFilesDir`. A new [service] in the same harness is the app started again.
 *
 * Time passing moves both clocks ([pass]); the user changing the date moves only the wall clock ([setDate]); a restart
 * of the phone starts elapsedRealtime again ([reboot]).
 */
internal class LockHarness(val dir: File, loadWaitMs: Long = LockService.LOAD_WAIT_MS) {
    val worker = CountingThread("test-lock")
    val main = TestMain()
    val box = LockTestBox()
    val wall = AtomicLong(Lx.T0)
    val elapsed = AtomicLong(Lx.UPTIME)
    val parts = CopyOnWriteArrayList<WipePart>()
    val wipes = AtomicInteger()
    /** How far each of those wipes was asked to reach (F7: the duress code always asks for EVERYTHING). */
    val reaches = CopyOnWriteArrayList<WipeReach>()
    val wipeInstalled = AtomicBoolean(true)
    val wipeRunning = AtomicBoolean(false)
    private val salts = AtomicInteger(1)

    val wiring = LockWiring(
        thread = { worker },
        main = { main },
        box = { box },
        wallMs = { wall.get() },
        elapsedMs = { elapsed.get() },
        random = { b ->
            val fill = salts.getAndIncrement()
            for (i in b.indices) b[i] = (i * 3 + fill).toByte()
        },
        registerWipePart = { parts.add(it) },
        startWipe = { reach ->
            reaches.add(reach)
            wipes.incrementAndGet()
        },
        iterations = Lx.ITERATIONS,
        loadWaitMs = loadWaitMs,
        canWipe = { wipeInstalled.get() },
        wiping = { wipeRunning.get() },
    )

    val lockDir: File get() = File(dir, LockService.DIR)
    val file: File get() = File(lockDir, LockService.FILE)

    fun service(): LockService = SecuredLocks.build(dir, wiring)

    /** [ms] really pass: the wall clock and elapsedRealtime both move on. */
    fun pass(ms: Long) {
        wall.addAndGet(ms)
        elapsed.addAndGet(ms)
    }

    /** The user sets the phone's date to [wallMs]; no time passes. */
    fun setDate(wallMs: Long) = wall.set(wallMs)

    /** The phone restarts after being off for [offMs]; it has been up [uptime] since. The wall clock moves on by both. */
    fun reboot(offMs: Long, uptime: Long = 30 * Lx.SECOND) {
        wall.addAndGet(offMs + uptime)
        elapsed.set(uptime)
    }

    /** Runs one call and waits until its answer has arrived on the main thread. */
    fun <T> call(block: (SecuredCallback<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        block(a)
        awaitIdle()
        return a
    }

    /** Waits until the lock thread and the main thread are both empty. */
    fun awaitIdle(timeoutMs: Long = 10_000) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        var quiet = 0
        while (quiet < 3) {
            check(System.nanoTime() < end) { "lock never went idle" }
            val idle = worker.pending.get() == 0 && main.thread.pending.get() == 0
            quiet = if (idle) quiet + 1 else 0
            Thread.sleep(2)
        }
    }

    fun shutdown() {
        worker.shutdownNow()
        main.thread.shutdownNow()
    }
}

/** Every status a lock listener heard, with its thread. */
internal class LockRecorder : LockListener {
    val statuses = CopyOnWriteArrayList<LockStatus>()
    val threads = CopyOnWriteArrayList<String>()

    override fun onLockChanged(status: LockStatus) {
        threads.add(Thread.currentThread().name)
        statuses.add(status)
    }
}

/** The engine's session listener: how often it was told, and on which thread. */
internal class SessionHook : () -> Unit {
    val calls = AtomicInteger()
    val threads = CopyOnWriteArrayList<String>()

    override fun invoke() {
        threads.add(Thread.currentThread().name)
        calls.incrementAndGet()
    }
}
