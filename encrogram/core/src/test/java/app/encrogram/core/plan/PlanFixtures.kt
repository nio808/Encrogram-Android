package app.encrogram.core.plan

import app.encrogram.core.api.PlanListener
import app.encrogram.core.api.PlanState
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.internal.Answer
import app.encrogram.core.internal.CountingThread
import app.encrogram.core.internal.MainThread
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The activation server's signing key, made fresh for each test: a real P-256 key pair, as the server's `openssl` makes. */
internal class TestSigner(val kid: String = "k1", curve: String = "secp256r1") {
    private val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    /** What a build carries (`PlanConfig.keys`): base64 of the X.509 SubjectPublicKeyInfo. */
    val publicB64: String = Base64.getEncoder().encodeToString(pair.public.encoded)

    val keys: Map<String, String> get() = mapOf(kid to publicB64)

    /** A DER ECDSA signature with SHA-256 over [bytes]. */
    fun sign(bytes: ByteArray): ByteArray {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(pair.private)
        s.update(bytes)
        return s.sign()
    }
}

/** Values shared by the plan tests. Times are in December 2026, like the protocol's example. */
internal object Fx {
    const val CODE = "ENCRO-7K2M9-ABCDE-FGHJK"
    const val CODE2 = "ENCRO-AAAAA-BBBBB-CCCCC"
    const val SMP = "smpPassword1"
    const val XFTP = "xftpPassword1"
    const val MINUTE = 60_000L
    const val HOUR = 3_600_000L
    const val DAY = 86_400_000L
    const val T0 = 1_796_500_000_000L

    /** elapsedRealtime when a test starts: the phone has been up ten hours. */
    const val UPTIME = 10 * HOUR
    const val EXP = T0 + 30 * DAY
    const val GRACE = 3 * DAY
    const val BASE = "https://chat.example.com/v1/plan/"

    const val LIMITS = """{"files":true,"maxFileBytes":104857600,"groups":true,"maxGroupMembers":20,"names":true,"passes":3}"""
    const val GUEST_LIMITS = """{"files":false,"maxFileBytes":0,"groups":false,"maxGroupMembers":null,"names":false,"passes":0}"""

    /** A device token's 32 bytes; [fill] makes another phone's. */
    fun device(fill: Int = 1): ByteArray = ByteArray(32) { (it * 7 + fill).toByte() }

    fun tag(device: ByteArray): String = PlanRecord.deviceTag(device)

    /** A grant's JSON as the server signs it (protocol §4). [extra] is appended inside the object (unknown fields). */
    fun grantJson(
        device: String,
        iat: Long = T0,
        exp: Long = EXP,
        grace: Long = GRACE,
        refresh: Long = DAY,
        kind: String = "plan",
        plan: String = "plus-30",
        limits: String = LIMITS,
        extra: String = "",
    ): String =
        """{"v":1,"kind":"$kind","plan":"$plan","device":"$device","iat":$iat,"exp":$exp,"graceMs":$grace,"refreshMs":$refresh,"limits":$limits$extra}"""

    fun url(bytes: ByteArray): String = PlanJson.url(bytes)

    /** The body of a `200` answer to `activate`. [smp] and [xftp] are JSON values (quoted strings, `null`, numbers). */
    fun answer(
        signer: TestSigner,
        grant: ByteArray,
        smp: String = "\"$SMP\"",
        xftp: String = "\"$XFTP\"",
        sig: ByteArray = signer.sign(grant),
        kid: String = signer.kid,
    ): String = """{"grant":"${url(grant)}","sig":"${url(sig)}","kid":"$kid","smp":$smp,"xftp":$xftp}"""

    /** A record as the service stores it after a good activation, checked by the verifier like a real one. */
    fun record(
        signer: TestSigner,
        device: ByteArray,
        grant: String = grantJson(tag(device)),
        smp: String = SMP,
        xftp: String? = XFTP,
        fetchedAt: Long = T0,
        clock: Long = T0,
        clockElapsed: Long = UPTIME,
        ended: Boolean = false,
        code: String = CODE,
    ): PlanRecord {
        val bytes = grant.toByteArray(Charsets.UTF_8)
        val checked = GrantVerifier(signer.keys).verifyBytes(bytes, signer.sign(bytes), signer.kid, tag(device), smp, xftp ?: JSONObject.NULL)
        val ok = checked as GrantVerifier.Result.Ok
        return PlanRecord(code, device, bytes, ok.sig, signer.kid, ok.smp, ok.xftp, fetchedAt, clock, clockElapsed, ended, ok.grant)
    }

    /** The device token a request carried, as bytes. */
    fun deviceOf(request: FakePlanHost.Request): ByteArray = PlanJson.fromUrl(request.json.opt("device"))!!
}

/**
 * A box that seals nothing (the JVM has no Android Keystore) but marks what it sealed with [MARK], so a test can see the
 * file went through it. [openFailure] / [sealFailure]: what open or seal throws, when set; [sealFailuresLeft]: how many of
 * the next seals fail before sealing works again (a write that fails once); [openDelayMs]: a slow Keystore;
 * [openGate] / [sealGate]: a Keystore that holds open or seal until the test counts the latch down (at most
 * [GATE_MAX_S], so a failed test never hangs). [seals] counts every seal tried: every write of the record.
 */
internal class PlanTestBox : BackupStore.Box {
    @Volatile var openFailure: Exception? = null
    @Volatile var sealFailure: Exception? = null
    @Volatile var openDelayMs = 0L
    @Volatile var openGate: CountDownLatch? = null
    @Volatile var sealGate: CountDownLatch? = null
    val sealFailuresLeft = AtomicInteger()
    val opens = AtomicInteger()
    val seals = AtomicInteger()

    override fun seal(plain: ByteArray): ByteArray {
        seals.incrementAndGet()
        sealGate?.await(GATE_MAX_S, TimeUnit.SECONDS)
        sealFailure?.let { throw it }
        if (sealFailuresLeft.getAndUpdate { maxOf(0, it - 1) } > 0) throw RuntimeException("keystore busy")
        return byteArrayOf(MARK) + plain
    }

    override fun open(sealed: ByteArray): ByteArray {
        opens.incrementAndGet()
        openGate?.await(GATE_MAX_S, TimeUnit.SECONDS)
        if (openDelayMs > 0) Thread.sleep(openDelayMs)
        openFailure?.let { throw it }
        if (sealed.isEmpty() || sealed[0] != MARK) throw IllegalArgumentException("format")
        return sealed.copyOfRange(1, sealed.size)
    }

    companion object {
        const val MARK: Byte = 0x5A
        const val GATE_MAX_S = 10L
    }
}

/**
 * Our activation server as [PlanClient] sees it ([PlanHost]): every request is kept (path, parsed body, thread) and
 * answered by [answer] (null: no answer at all).
 */
internal class FakePlanHost : PlanHost {
    /** A status and a body; [declared] false: no length header (a chunked answer), so only the read cap stops a big body. */
    class Reply(val status: Int, val body: String? = null, val declared: Boolean = true)

    class Request(val path: PlanPath, val json: JSONObject, val thread: String)

    val requests = CopyOnWriteArrayList<Request>()

    @Volatile var answer: (Request) -> Reply? = { null }

    override fun <T> post(path: PlanPath, body: ByteArray, read: (code: Int, declaredLength: Long, body: InputStream?) -> T): T {
        val request = Request(path, JSONObject(String(body, Charsets.UTF_8)), Thread.currentThread().name)
        requests.add(request)
        val r = answer(request) ?: throw IOException("https://chat.example.com/v1/plan/" + path.wire)
        val bytes = r.body?.toByteArray(Charsets.UTF_8)
        val declared = if (r.declared && bytes != null) bytes.size.toLong() else -1L
        return read(r.status, declared, bytes?.inputStream())
    }
}

/**
 * A tiny activation server for the service tests: signs a grant for whatever device token it is sent, with [signer]'s
 * key (a test may swap it, as the server's key rotation would) and the times, passwords and limits set on it; or
 * answers [error] (`{"error": code}` with its status), or nothing while [down].
 */
internal class TestServer(@Volatile var signer: TestSigner) {
    @Volatile var iat = Fx.T0
    @Volatile var exp = Fx.EXP
    @Volatile var grace = Fx.GRACE
    @Volatile var refresh = Fx.DAY
    @Volatile var smp = Fx.SMP
    @Volatile var xftp: String? = Fx.XFTP
    @Volatile var kind = "plan"
    @Volatile var limits = Fx.LIMITS
    @Volatile var error: Pair<Int, String>? = null
    @Volatile var down = false
    @Volatile var passes = """{"passes":[],"left":3,"per":3,"guestDays":14}"""

    fun reply(request: FakePlanHost.Request): FakePlanHost.Reply? {
        if (down) return null
        error?.let { (status, code) -> return FakePlanHost.Reply(status, """{"error":"$code"}""") }
        return when (request.path) {
            PlanPath.ACTIVATE -> {
                val grant = Fx.grantJson(Fx.tag(Fx.deviceOf(request)), iat, exp, grace, refresh, kind, limits = limits).toByteArray()
                FakePlanHost.Reply(200, Fx.answer(signer, grant, "\"$smp\"", xftp?.let { "\"$it\"" } ?: "null"))
            }
            PlanPath.PASSES -> FakePlanHost.Reply(200, passes)
            PlanPath.RELEASE -> FakePlanHost.Reply(200, """{"ok":true}""")
        }
    }
}

/**
 * The main thread of a plan test: posts run on "test-main"; timers wait until [fireTimers], like the engine tests'
 * `TestMain`, and each keeps the delay it was posted with, so a test sees how long the plan's one timer waits
 * ([lastDelay]) and whether any timer is waiting at all ([pendingTimers]). The main thread has no cancel, so a replaced
 * plan timer stays in the list until fired, and then does nothing: "no timer" is checked after a [fireTimers].
 */
internal class PlanTestMain : MainThread {
    val thread = CountingThread("test-main")
    private val timers = CopyOnWriteArrayList<Pair<Runnable, Long>>()

    override fun post(task: Runnable) = thread.execute(task)

    override fun postDelayed(task: Runnable, delayMs: Long) {
        timers.add(task to delayMs)
    }

    /** Runs every timer posted so far, whatever its delay. */
    fun fireTimers() {
        val due = ArrayList(timers)
        timers.removeAll(due.toSet())
        for ((task, _) in due) thread.execute(task)
    }

    /** Runs only the timer posted first and leaves the rest waiting: an older, replaced timer fired on its own. */
    fun fireFirst() {
        val (task, _) = timers.removeAt(0)
        thread.execute(task)
    }

    fun pendingTimers(): Int = timers.size

    /** The delay of the timer posted last: the plan's live timer, when nothing else (a reload) was posted after it. */
    fun lastDelay(): Long = timers.last().second
}

/**
 * [PlanService]'s world in a test: [server] behind [host], the plan thread "test-plan", [main] ("test-main", timers fired
 * by hand), a plain [box], two clocks set by hand: the wall clock [wall] (starts at [Fx.T0]) and elapsedRealtime
 * [elapsed] (starts at [Fx.UPTIME]), and device tokens that are `Fx.device(1)`, `Fx.device(2)`... in the order they are
 * made. [dir] stands for `noBackupFilesDir`.
 *
 * Time passing moves both clocks ([pass]); the user changing the date moves only the wall clock ([setDate]). A test that
 * only moves [wall] forward still means "time passed" to the plan's clock (the wall clock may always move trusted time
 * forward), but not to the gap between automatic asks, which runs on [elapsed].
 */
internal class PlanHarness(val dir: File, val signer: TestSigner = TestSigner()) {
    val server = TestServer(signer)
    val host = FakePlanHost().apply { answer = { server.reply(it) } }
    val worker = CountingThread("test-plan")
    val main = PlanTestMain()
    val box = PlanTestBox()
    val wall = AtomicLong(Fx.T0)
    val elapsed = AtomicLong(Fx.UPTIME)
    private val tokens = AtomicInteger(1)

    /** Every base address a host was made for. */
    val bases = CopyOnWriteArrayList<String>()

    val wiring = wiringWith(PlanService.LOAD_WAIT_MS)

    /** This world's wiring with the first read waiting at most [loadWaitMs] for the load. */
    private fun wiringWith(loadWaitMs: Long) = PlanWiring(
        host = { base -> bases.add(base); host },
        thread = { worker },
        main = { main },
        box = { box },
        wallMs = { wall.get() },
        elapsedMs = { elapsed.get() },
        random = { bytes ->
            val fill = tokens.getAndIncrement()
            for (i in bytes.indices) bytes[i] = (i * 7 + fill).toByte()
        },
        loadWaitMs = loadWaitMs,
    )

    /** [ms] really pass: the wall clock and elapsedRealtime both move on. */
    fun pass(ms: Long) {
        wall.addAndGet(ms)
        elapsed.addAndGet(ms)
    }

    /** The user sets the phone's date to [wallMs]; no time passes. */
    fun setDate(wallMs: Long) = wall.set(wallMs)

    val planDir: File get() = File(dir, PlanService.DIR)
    val file: File get() = File(planDir, PlanService.FILE)

    /** A plan service in this world; [loadWaitMs]: a shorter first wait, for a test whose load is held on purpose. */
    fun service(keys: Map<String, String> = signer.keys, loadWaitMs: Long = PlanService.LOAD_WAIT_MS): PlanService =
        PlanService(planDir, Fx.BASE, keys, if (loadWaitMs == wiring.loadWaitMs) wiring else wiringWith(loadWaitMs))

    /** Runs one call and waits until its answer has arrived on the main thread. */
    fun <T> call(block: (SecuredCallback<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        block(a)
        awaitIdle()
        return a
    }

    /** Waits until the plan thread and the main thread are both empty. */
    fun awaitIdle(timeoutMs: Long = 10_000) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        var quiet = 0
        while (quiet < 3) {
            check(System.nanoTime() < end) { "plan never went idle" }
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

/** Every status a plan listener heard, with its thread. */
internal class PlanRecorder : PlanListener {
    val statuses = CopyOnWriteArrayList<PlanStatus>()
    val threads = CopyOnWriteArrayList<String>()

    override fun onPlanChanged(status: PlanStatus) {
        threads.add(Thread.currentThread().name)
        statuses.add(status)
    }

    fun states(): List<PlanState> = statuses.map { it.state }
}

/** The engine's [app.encrogram.core.api.RelayAccess] listener: how often it was told the grant may have changed. */
internal class EngineHook : Runnable {
    val calls = AtomicInteger()
    val threads = CopyOnWriteArrayList<String>()

    override fun run() {
        threads.add(Thread.currentThread().name)
        calls.incrementAndGet()
    }
}
