package app.encrogram.core.internal

import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.internal.FakeCore.Companion.result
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** B7 "Keep messages" through the engine on the fake core: the core's chat item TTL, read and set for profile 1. */
class RetentionEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: EngineHarness
    private val core get() = h.core

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        h = EngineHarness(tmp.newFolder("nobackup"))
        h.startRunning()
    }

    @After
    fun tearDown() = h.close()

    private fun <T> answer(call: (Answer<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        call(a)
        h.awaitIdle()
        return a
    }

    @Test
    fun keepAllReadsAsNull() {
        core.exact("/_ttl 1", result("chatItemTTL", "\"chatItemTTL\":null"))
        assertNull(answer<Int?> { h.engine.messageRetentionDays(it) }.value())
    }

    @Test
    fun aMonthReadsAsThirtyDays() {
        core.exact("/_ttl 1", result("chatItemTTL", "\"chatItemTTL\":2592000"))
        assertEquals(30, answer<Int?> { h.engine.messageRetentionDays(it) }.value())
    }

    @Test
    fun settingAWeekSendsSecondsAndReloadsTheList() {
        core.exact("/_ttl 1 604800", result("cmdOk"))
        val before = core.sent("/_get chats").size
        answer<Unit> { h.engine.setMessageRetentionDays(7, it) }.value()
        assertEquals(1, core.sent("/_ttl 1 604800").size)
        assertTrue("older messages may be gone: the list reloads", core.sent("/_get chats").size > before)
    }

    @Test
    fun foreverSendsZero() {
        core.exact("/_ttl 1 0", result("cmdOk"))
        answer<Unit> { h.engine.setMessageRetentionDays(null, it) }.value()
        assertEquals(1, core.sent("/_ttl 1 0").size)
    }

    @Test
    fun zeroDaysIsRefusedBeforeTheCore() {
        val a = answer<Unit> { h.engine.setMessageRetentionDays(0, it) }
        assertEquals(Kind.NOT_ALLOWED, a.error().kind)
        assertTrue(core.sent("/_ttl").isEmpty())
    }
}
