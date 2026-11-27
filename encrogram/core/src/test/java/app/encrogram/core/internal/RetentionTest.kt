package app.encrogram.core.internal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetentionTest {

    @Test
    fun commandsMatchTheCoreParser() {
        assertEquals("/_ttl 1 604800", Retention.setCommand(1, 7))
        assertEquals("/_ttl 1 2592000", Retention.setCommand(1, 30))
        assertEquals("/_ttl 3 31536000", Retention.setCommand(3, 365))
        assertEquals("/_ttl 1 0", Retention.setCommand(1, null))
        assertEquals("/_ttl 1", Retention.getCommand(1))
    }

    @Test
    fun rangeIsChecked() {
        assertTrue(Retention.valid(null))
        assertTrue(Retention.valid(1))
        assertFalse(Retention.valid(0))
        assertFalse(Retention.valid(-7))
        assertFalse(Retention.valid(Retention.MAX_DAYS + 1))
    }

    @Test(expected = IllegalArgumentException::class)
    fun setRefusesZeroDays() {
        Retention.setCommand(1, 0)
    }

    @Test
    fun readsTheResult() {
        assertNull(Retention.daysOf(JSONObject("""{"type":"chatItemTTL","chatItemTTL":null}""")))
        assertNull(Retention.daysOf(JSONObject("""{"type":"chatItemTTL","chatItemTTL":0}""")))
        assertNull(Retention.daysOf(JSONObject("""{"type":"chatItemTTL"}""")))
        assertEquals(30, Retention.daysOf(JSONObject("""{"type":"chatItemTTL","chatItemTTL":2592000}""")))
        assertEquals(1, Retention.daysOf(JSONObject("""{"type":"chatItemTTL","chatItemTTL":3600}""")))   // an hour, set elsewhere
        assertEquals(Retention.MAX_DAYS, Retention.daysOf(JSONObject("""{"type":"chatItemTTL","chatItemTTL":9999999999}""")))
    }
}
