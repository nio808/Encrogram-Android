package app.encrogram.core.internal

import org.json.JSONArray
import org.json.JSONObject

/**
 * Deep JSON equality (key order ignored, numbers by value), and a JSONObject's key set.
 * The real org.json has `similar` and `keySet`, but under AGP 9's built-in Kotlin the unit-test compile sees
 * Android's org.json first, which has neither. Only methods both share are used here.
 */
internal fun sameJson(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject -> {
        val keys = jsonKeys(a)
        keys == jsonKeys(b) && keys.all { sameJson(a.get(it), b.get(it)) }
    }
    a is JSONArray && b is JSONArray -> a.length() == b.length() && (0 until a.length()).all { sameJson(a.get(it), b.get(it)) }
    a is Number && b is Number -> a.toDouble() == b.toDouble()
    else -> a == b
}

internal fun jsonKeys(o: JSONObject): Set<String> = o.keys().asSequence().toSet()
