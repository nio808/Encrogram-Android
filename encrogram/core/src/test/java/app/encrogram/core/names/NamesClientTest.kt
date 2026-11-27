package app.encrogram.core.names

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream

/** Reading a name record: the path, the status, the body cap and the record's shape (route A, runbook 14.4). */
class NamesClientTest {

    private val sfx = "names.example.com"
    private val link = "https://encrogram.nytmanager.com/a#x7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789"

    private fun record(name: String = "alice.$sfx", contact: String = "\"$link\"") =
        """{"name":"$name","simplexContact":[$contact],"simplexChannel":[],"nickname":"","website":"","location":"",
           "owner":"","resolver":"","eth":null,"btc":null,"xmr":null,"dot":null}"""

    private fun ok(body: String) = NamesClient.answer(200, body.length.toLong(), body.byteInputStream())

    private fun failure(r: NamesClient.Result): NamesClient.Failure = (r as NamesClient.Result.Failed).failure

    @Test
    fun thePathIsTheLabelAndTheSuffixOnly() {
        assertEquals("alice.$sfx.json", NamesClient.fileName("alice", sfx))
        assertEquals("a-1b.x.json", NamesClient.fileName("a-1b", "x"))
        // Only an exact label: no '@', no upper case, no suffix, nothing that could leave the folder.
        listOf("Alice", "@alice", "alice.$sfx", "ab", "al/ce", "..", "a%2fb", "alice?x", " alice").forEach {
            assertNull(it, NamesClient.fileName(it, sfx))
        }
        listOf("Names.example.com", "names..com", "a/b", "", "x.", "names.example.com/../x", "na_mes.com").forEach {
            assertNull(it, NamesClient.fileName("alice", it))
        }
    }

    @Test
    fun theHostFetchesNothingButANameFile() {
        assertTrue(NamesClient.validFileName("alice.$sfx.json"))
        listOf("../alice.json", "a/b.json", "Alice.json", "alice.json?x", "alice%2f.json", "alice.$sfx", ".json", "a..b.json")
            .forEach { assertFalse(it, NamesClient.validFileName(it)) }
    }

    @Test
    fun theBaseFollowsTheBackupAddressRules() {
        assertTrue(NamesClient.validBase("https://encrogram.nytmanager.com/names/"))
        assertTrue(NamesClient.validBase("https://encrogram.nytmanager.com:8443/names/"))
        listOf(null, "", "http://encrogram.nytmanager.com/names/", "https://encrogram.nytmanager.com/names",
            "https://user@encrogram.nytmanager.com/names/", "https://encrogram.nytmanager.com/names/?q=1",
            "https://encrogram.nytmanager.com/names/#f", "https:///names/", "https://encrogram.nytmanager.com/na mes/")
            .forEach { assertFalse("$it", NamesClient.validBase(it)) }
    }

    @Test
    fun aRecordGivesItsNameAndFirstContact() {
        val r = ok(record(contact = "\"$link\",\"https://encrogram.nytmanager.com/a#other\"")) as NamesClient.Result.Found
        assertEquals("alice.$sfx", r.record.name)
        assertEquals(link, r.record.contact)
        assertFalse("never prints the link", r.toString().contains("a#") || r.record.toString().contains("a#"))
    }

    @Test
    fun statusCodes() {
        assertSame(NamesClient.Result.NotFound, NamesClient.answer(404, -1, null))
        assertEquals(NamesClient.Result.Failed(NamesClient.Failure.BUSY, 429), NamesClient.answer(429, -1, null))
        for (code in listOf(500, 502, 503, 301, 302, 307, 403, 410, 204)) {
            assertEquals("$code", NamesClient.Result.Failed(NamesClient.Failure.SERVER, code), NamesClient.answer(code, -1, null))
        }
    }

    @Test
    fun bodiesAreCapped() {
        // Declared too large: not read at all.
        val untouchable = object : InputStream() {
            override fun read(): Int = throw AssertionError("read")
        }
        assertEquals(NamesClient.Failure.TOO_LARGE, failure(NamesClient.answer(200, NamesClient.MAX_BODY_BYTES + 1L, untouchable)))
        // Not declared (chunked): read up to the cap and refused one byte over it.
        val big = record() + " ".repeat(NamesClient.MAX_BODY_BYTES)
        assertEquals(NamesClient.Failure.TOO_LARGE, failure(NamesClient.answer(200, -1, big.byteInputStream())))
        // Exactly at the cap is still a record.
        val atCap = record().let { it + " ".repeat(NamesClient.MAX_BODY_BYTES - it.length) }
        assertEquals(NamesClient.MAX_BODY_BYTES, atCap.length)
        assertTrue(NamesClient.answer(200, -1, atCap.byteInputStream()) is NamesClient.Result.Found)
    }

    @Test
    fun anythingButARecordIsABadRecord() {
        val bad = listOf(
            "", "not json", "[]", "null", "\"alice\"", "{}",
            record(name = ""), """{"simplexContact":["$link"]}""", """{"name":5,"simplexContact":["$link"]}""",
            """{"name":"alice.$sfx"}""", record(contact = ""), record(contact = "null"), record(contact = "{\"a\":1}"),
            record(contact = "\"\""), """{"name":"alice.$sfx","simplexContact":"$link"}""",
        )
        for (body in bad) assertEquals(body, NamesClient.Failure.BAD_RECORD, failure(ok(body)))
        assertEquals(NamesClient.Failure.BAD_RECORD, failure(NamesClient.answer(200, -1, null)))
        // Not UTF-8: refused, never decoded with replacement characters.
        val latin1 = record(name = "alé.$sfx").toByteArray(Charsets.ISO_8859_1)
        assertEquals(NamesClient.Failure.BAD_RECORD, failure(NamesClient.answer(200, latin1.size.toLong(), latin1.inputStream())))
    }

    @Test
    fun noAnswerIsNetworkAndThePathIsExact() {
        val asked = ArrayList<String>()
        val down = NamesClient(object : NamesHost {
            override fun <T> get(fileName: String, read: (Int, Long, InputStream?) -> T): T {
                asked.add(fileName)
                throw IOException("https://encrogram.nytmanager.com/names/$fileName")
            }
        })
        assertEquals(NamesClient.Result.Failed(NamesClient.Failure.NETWORK), down.get("alice", sfx))
        assertEquals(listOf("alice.$sfx.json"), asked)

        val broken = NamesClient(object : NamesHost {
            override fun <T> get(fileName: String, read: (Int, Long, InputStream?) -> T): T = throw IllegalStateException("x")
        })
        assertEquals(NamesClient.Result.Failed(NamesClient.Failure.NETWORK), broken.get("alice", sfx))

        // A read that breaks halfway is no answer either.
        val cut = NamesClient(object : NamesHost {
            override fun <T> get(fileName: String, read: (Int, Long, InputStream?) -> T): T =
                read(200, -1, object : InputStream() {
                    override fun read(): Int = throw IOException("reset")
                    override fun read(b: ByteArray, off: Int, len: Int): Int = throw IOException("reset")
                })
        })
        assertEquals(NamesClient.Result.Failed(NamesClient.Failure.NETWORK), cut.get("alice", sfx))
    }

    @Test
    fun theHttpsHostRefusesAnythingElseBeforeConnecting() {
        val read = { _: Int, _: Long, _: InputStream? -> throw AssertionError("connected") }
        for ((base, file) in listOf(
            "http://encrogram.nytmanager.com/names/" to "alice.$sfx.json",
            "https://encrogram.nytmanager.com/names" to "alice.$sfx.json",
            "https://encrogram.nytmanager.com/names/" to "../alice.json",
            "https://encrogram.nytmanager.com/names/" to "alice.$sfx.json?x=1",
        )) {
            try {
                HttpsNamesHost(base).get(file, read)
                throw AssertionError("fetched $base$file")
            } catch (e: IOException) {
                assertFalse("never names the address", e.message.orEmpty().contains("nytmanager"))
            }
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun onlyALabelBuildsAPath() {
        NamesClient(object : NamesHost {
            override fun <T> get(fileName: String, read: (Int, Long, InputStream?) -> T): T = throw AssertionError("asked")
        }).get("../x", sfx)
    }
}
