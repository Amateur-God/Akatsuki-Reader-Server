package suwayomi.tachidesk.akatsuki

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.akatsuki.cloudflare.BrowserFetch
import suwayomi.tachidesk.akatsuki.cloudflare.ClearanceAgents
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class BrowserFetchTest {
    private val hints = ClearanceAgents.BrowserHints("Chrome/144", "\"Chromium\";v=\"144\"", "?0", "\"Linux\"")

    @Test
    fun `client hints go with the browser's user agent only`() {
        val request = Request.Builder().url("https://kagane.moe/api").build()
        val pinned = ClearanceAgents.pinnedRequest(request, "Chrome/144", hints)
        assertEquals("Chrome/144", pinned.header("User-Agent"))
        assertEquals("\"Chromium\";v=\"144\"", pinned.header("sec-ch-ua"))
        assertEquals("?0", pinned.header("sec-ch-ua-mobile"))
        assertEquals("\"Linux\"", pinned.header("sec-ch-ua-platform"))

        val flare = ClearanceAgents.pinnedRequest(request, "FlareSolverr Chrome", hints)
        assertEquals("FlareSolverr Chrome", flare.header("User-Agent"))
        assertNull(flare.header("sec-ch-ua"))
    }

    @Test
    fun `an extension's own client hints are kept`() {
        val request =
            Request
                .Builder()
                .url("https://kagane.moe/api")
                .header("User-Agent", "Chrome/144")
                .header("sec-ch-ua", "custom")
                .build()
        val pinned = ClearanceAgents.pinnedRequest(request, "Chrome/144", hints)
        assertEquals("custom", pinned.header("sec-ch-ua"))
        assertEquals("?0", pinned.header("sec-ch-ua-mobile"))
    }

    @Test
    fun `hints survive a restart`() {
        assertEquals(hints, ClearanceAgents.parseHints(ClearanceAgents.formatHints(hints)))
        assertNull(ClearanceAgents.parseHints("half\tline\n"))
        assertNull(ClearanceAgents.parseHints(null))
    }

    @Test
    fun `challenge pages are told from block pages`() {
        assertTrue(BrowserFetch.isChallengeBody("<title>Just a moment...</title><script src=\"/cdn-cgi/challenge-platform/x\">"))
        assertFalse(BrowserFetch.isChallengeBody("<h1 data-translate=\"block_headline\">Sorry, you have been blocked</h1>"))
        assertFalse(BrowserFetch.isChallengeBody("{\"error\":\"forbidden\"}"))
    }

    @Test
    fun `origins and cookies`() {
        assertEquals("https://kagane.moe", BrowserFetch.originOf("https://kagane.moe/a/b?c=d".toHttpUrl()))
        assertEquals("http://localhost:4600", BrowserFetch.originOf("http://localhost:4600/x".toHttpUrl()))
        assertEquals(
            listOf("a" to "1", "cf_clearance" to "x=y", "b" to ""),
            BrowserFetch.parseCookieHeader("a=1; cf_clearance=x=y; b=; =bad; junk"),
        )
        assertTrue(BrowserFetch.passesThroughFetch("Authorization"))
        assertTrue(BrowserFetch.passesThroughFetch("X-Token"))
        assertFalse(BrowserFetch.passesThroughFetch("Cookie"))
        assertFalse(BrowserFetch.passesThroughFetch("Accept-Encoding"))
        assertFalse(BrowserFetch.passesThroughFetch("sec-ch-ua"))
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun `the browser's answer becomes the response`() {
        val bytes = ByteArray(256) { it.toByte() }
        val request = Request.Builder().url("https://kagane.moe/img").build()
        val response =
            BrowserFetch.buildResponse(
                request,
                buildJsonObject {
                    put("status", 200)
                    put("statusText", "OK")
                    put("url", "https://kagane.moe/img")
                    put(
                        "headers",
                        JsonArray(
                            listOf(
                                JsonArray(listOf(JsonPrimitive("content-type"), JsonPrimitive("image/png"))),
                                JsonArray(listOf(JsonPrimitive("content-encoding"), JsonPrimitive("gzip"))),
                                JsonArray(listOf(JsonPrimitive("content-length"), JsonPrimitive("99"))),
                            ),
                        ),
                    )
                    put("body", Base64.encode(bytes))
                },
            )
        assertEquals(200, response.code)
        assertNull(response.header("Content-Encoding"))
        assertNull(response.header("Content-Length"))
        assertEquals("browser", response.header(BrowserFetch.VIA_HEADER))
        assertEquals("image/png", response.body.contentType().toString())
        assertContentEquals(bytes, response.body.bytes())
    }

    @Test
    fun `a redirect the browser followed is handed back to OkHttp`() {
        val request = Request.Builder().url("https://kagane.moe/a").build()
        val answer =
            buildJsonObject {
                put("status", 200)
                put("url", "https://kagane.moe/b")
                put("redirected", true)
                put("headers", JsonArray(emptyList()))
                put("body", "")
            }
        val response = BrowserFetch.buildResponse(request, answer)
        assertEquals(307, response.code)
        assertEquals("https://kagane.moe/b", response.header("Location"))

        val post = request.newBuilder().post("x".toRequestBody()).build()
        assertEquals(200, BrowserFetch.buildResponse(post, answer).code)
    }

    @Test
    fun `the fetch script carries the body and leaves out what fetch can't send`() {
        val request =
            Request
                .Builder()
                .url("https://kagane.moe/api")
                .header("Authorization", "Bearer t")
                .header("Cookie", "a=1")
                .header("Referer", "https://kagane.moe/series/1")
                .post("{\"q\":1}".toRequestBody())
                .build()
        val script = BrowserFetch.fetchScript(request, 5.seconds)
        assertTrue("\"Authorization\",\"Bearer t\"" in script)
        assertFalse("a=1" in script)
        assertTrue("\"referrer\":\"https://kagane.moe/series/1\"" in script)
        assertTrue("\"body\":\"eyJxIjoxfQ==\"" in script)

        val crossOrigin =
            request
                .newBuilder()
                .header("Referer", "https://other.site/")
                .get()
                .build()
        val get = BrowserFetch.fetchScript(crossOrigin, 5.seconds)
        assertTrue("\"referrer\":null" in get)
        assertTrue("\"body\":null" in get)
    }
}
