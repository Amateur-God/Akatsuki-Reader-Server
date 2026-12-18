package suwayomi.tachidesk.akatsuki.cloudflare

/*
 * Akatsuki fork addition: fetch through the server's browser when Cloudflare refuses the server's own requests.
 *
 * Some sites accept a Cloudflare clearance only from the browser that earned it: the server's browser gets through,
 * but the same cookie, sent by the server's HTTP client with the same user agent, is challenged again a minute later
 * (Cloudflare can tell the two apart by how they connect, not only by their headers). When that happens to a request,
 * this network interceptor repeats it as a fetch() from a page on the site, in the server's browser, and hands the
 * browser's answer back as if it had come from the site. Extensions keep working unchanged: their own interceptors
 * see the request and the response as before.
 *
 * The direct request always goes first, so a site that starts accepting the server again needs nothing undone. If the
 * browser is challenged too it reloads the site, which often clears the check by itself; if it still can't get
 * through, the original challenge goes on to the usual handling (FlareSolverr, then asking the user).
 */

import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefRendering
import org.cef.handler.CefRenderHandlerAdapter
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import suwayomi.tachidesk.server.serverConfig
import uy.kohesive.injekt.injectLazy
import xyz.nulldev.androidcompat.webkit.CefHelper
import xyz.nulldev.androidcompat.webkit.dispose
import java.awt.Rectangle
import java.nio.ByteBuffer
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JPanel
import kotlin.io.encoding.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

object BrowserFetch {
    private val logger = KotlinLogging.logger {}
    private val network: NetworkHelper by injectLazy()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** How long the browser may take to open a page on the site, Cloudflare's own check included. */
    private val PAGE_TIMEOUT = 40.seconds

    /** How long one fetch may take in the browser. */
    private val FETCH_TIMEOUT = 90.seconds

    /** A site whose page the browser couldn't open is left to the usual handling for this long. */
    private val FAILURE_BACKOFF = 1.minutes

    /** After the browser got through to a site, its challenges go to the browser first for this long. */
    private val REMEMBER_SUCCESS = 24.hours

    /** A page nobody fetched through for this long is closed. */
    private val IDLE_CLOSE = 5.minutes

    private val LOG_EVERY = 10.minutes

    private val pages = ConcurrentHashMap<String, Page>()
    private val workedAt = ConcurrentHashMap<String, Long>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val loggedAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var sweeping = false

    /** False when the server's browser is turned off or failed to start. */
    private fun browserUsable(): Boolean = serverConfig.kcefEnabled.value && CefHelper.cefApp.value.isSuccess

    private fun now() = System.currentTimeMillis()

    private fun within(
        at: Long?,
        span: Duration,
    ) = at != null && now() - at < span.inWholeMilliseconds

    private fun logOnce(
        key: String,
        message: () -> String,
    ) {
        val last = loggedAt[key]
        if (within(last, LOG_EVERY)) return
        loggedAt[key] = now()
        logger.info(message)
    }

    /**
     * Network interceptor: a request Cloudflare challenged even though it carried a clearance from the server's current
     * IP (or to a site the browser got through to lately) is repeated in the server's browser.
     */
    object Fallback : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)
            if (!isChallengeResponse(response)) return response

            val host = request.url.host
            val hadClearance = CloudflareChallenges.hasUsableClearance(request.url)
            if (!hadClearance && !within(workedAt[host], REMEMBER_SUCCESS)) return response
            if (within(failedAt[host], FAILURE_BACKOFF) || !browserUsable()) return response
            val body = request.body
            if (body != null && (body.isOneShot() || body.isDuplex())) return response

            logOnce("route:$host") {
                if (hadClearance) {
                    "Cloudflare challenged the server's own request to $host even with its clearance cookie; " +
                        "fetching it through the server's browser instead"
                } else {
                    "Cloudflare challenged a request to $host; fetching it through the server's browser, which got through lately"
                }
            }
            val routed =
                try {
                    fetch(request)
                } catch (e: Exception) {
                    logger.warn { "The server's browser could not fetch ${request.url.redact()}: ${e.message ?: e.javaClass.simpleName}" }
                    null
                }
            if (routed == null) {
                failedAt[host] = now()
                return response
            }
            failedAt.remove(host)
            workedAt[host] = now()
            logOnce("worked:$host") { "The server's browser got through to $host (HTTP ${routed.code})" }
            response.close()
            return routed
        }
    }

    /** True for a Cloudflare "Just a moment..." challenge (not its block page, which has nothing to solve). */
    fun isChallengeResponse(response: Response): Boolean {
        if (response.code != 403 && response.code != 503) return false
        // the browser joins repeated headers into one ("a, cloudflare"), so look for it anywhere
        if (response.headers("Server").none { it.contains("cloudflare", ignoreCase = true) }) return false
        if (response.header("cf-mitigated").equals("challenge", ignoreCase = true)) return true
        val body = runCatching { response.peekBody(PEEK_BYTES).string() }.getOrDefault("")
        return isChallengeBody(body)
    }

    internal fun isChallengeBody(body: String) =
        CHALLENGE_MARKERS.any { body.contains(it, ignoreCase = true) } && !CloudflareChallenges.isBlockPage(body)

    private val CHALLENGE_MARKERS = listOf("challenge-platform", "cf-chl", "Just a moment...")
    private const val PEEK_BYTES = 64 * 1024L

    /** The browser's answer to [request], or null when the browser is challenged too and could not get past it. */
    internal fun fetch(request: Request): Response? {
        val origin = originOf(request.url)
        val page = pages.computeIfAbsent(origin) { Page(it) }
        page.inUse.incrementAndGet()
        try {
            return runBlocking(Dispatchers.IO) {
                withTimeout(PAGE_TIMEOUT * 3 + FETCH_TIMEOUT * 2) {
                    val generation = page.open()
                    pushCookies(request)
                    val first = page.fetch(request)
                    if (!first.challenged) return@withTimeout first.response
                    // the browser's own clearance is no good either (an IP change, or it ran out): let it pass the check again
                    first.response.close()
                    page.recheck(generation)
                    val second = page.fetch(request)
                    if (!second.challenged) return@withTimeout second.response
                    second.response.close()
                    logger.warn { "The server's browser is challenged by Cloudflare on ${request.url.host} too; it needs a human" }
                    null
                }
            }
        } finally {
            page.lastUsed = now()
            page.inUse.decrementAndGet()
            sweepIdlePages()
        }
    }

    internal fun originOf(url: HttpUrl): String {
        val defaultPort = HttpUrl.defaultPort(url.scheme)
        return "${url.scheme}://${url.host}" + if (url.port != defaultPort) ":${url.port}" else ""
    }

    /** The page the browser keeps open on a site: Cloudflare's tiny trace page, which every Cloudflare site serves. */
    internal fun basePage(origin: String) = "$origin/cdn-cgi/trace"

    /** Cookie values already handed to the browser, so a newer value the site set in the browser is not overwritten. */
    private val pushedCookies = ConcurrentHashMap<String, String>()

    /**
     * Gives the browser the cookies the request carries (the server's, and any the extension added), except the
     * clearance: the browser keeps its own, the one Cloudflare accepts from it.
     */
    private fun pushCookies(request: Request) {
        val cookies = parseCookieHeader(request.header("Cookie")).filter { (name, _) -> name != CLEARANCE }
        if (cookies.isEmpty()) return
        val manager = CefCookieManager.getGlobalManager() ?: return
        val url = "${originOf(request.url)}/"
        for ((name, value) in cookies) {
            val key = "${request.url.host}\u0000$name"
            if (pushedCookies[key] == value) continue
            val cookie = CefCookie(name, value, request.url.host, "/", request.url.isHttps, false, Date(), null, false, null)
            if (manager.setCookie(url, cookie)) pushedCookies[key] = value
        }
    }

    internal fun parseCookieHeader(header: String?): List<Pair<String, String>> =
        header
            ?.split(';')
            ?.mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null else part.substring(0, eq).trim() to part.substring(eq + 1).trim()
            }?.filter { it.first.isNotEmpty() }
            .orEmpty()

    private const val CLEARANCE = "cf_clearance"

    private fun sweepIdlePages() {
        if (sweeping) return
        sweeping = true
        scope.launch {
            try {
                while (pages.isNotEmpty()) {
                    delay(1.minutes)
                    pages.values
                        .filter { it.inUse.get() == 0 && now() - it.lastUsed > IDLE_CLOSE.inWholeMilliseconds }
                        .forEach { page ->
                            if (pages.remove(page.origin, page)) page.close()
                        }
                }
            } finally {
                sweeping = false
            }
        }
    }

    private class FetchResult(
        val response: Response,
        val challenged: Boolean,
    )

    private class NoPaint : CefRenderHandlerAdapter() {
        override fun getViewRect(browser: CefBrowser): Rectangle = Rectangle(0, 0, 1280, 800)

        override fun onPaint(
            browser: CefBrowser,
            popup: Boolean,
            dirtyRects: Array<Rectangle>,
            buffer: ByteBuffer,
            width: Int,
            height: Int,
        ) {
            // nobody watches this browser
        }
    }

    /** One browser tab kept open on [origin], shared by every request to it. */
    private class Page(
        val origin: String,
    ) {
        val mutex = Mutex()
        val inUse = AtomicInteger()

        @Volatile
        var lastUsed = now()

        private var client: CefClient? = null
        private var browser: CefBrowser? = null

        /** Counts how often the page was (re)opened, so concurrent requests re-check it once, not once each. */
        @Volatile
        private var generation = 0

        /** Opens the page if it isn't, and returns its generation. */
        suspend fun open(): Int {
            browser?.let { if (generation > 0) return generation }
            return mutex.withLock {
                if (browser == null || generation == 0) {
                    reopen()
                }
                generation
            }
        }

        /** Loads the site itself so the browser passes Cloudflare's check again, unless another request just did. */
        suspend fun recheck(seen: Int) {
            mutex.withLock {
                if (generation != seen) return
                val tab = browser ?: return reopen()
                logger.info { "Cloudflare challenged the server's browser on $origin; loading the site so it can pass the check" }
                tab.loadURL("$origin/")
                if (!waitForPage(tab, "$origin/")) {
                    // leave the tab on the base page for the next try; this one goes to the usual handling
                    tab.loadURL(basePage(origin))
                    generation++
                    return
                }
                tab.loadURL(basePage(origin))
                waitForPage(tab, basePage(origin))
                generation++
            }
        }

        // called with the mutex held
        private suspend fun reopen() {
            close()
            val newClient = withTimeout(PAGE_TIMEOUT) { CefHelper.createClient() }
            val tab =
                newClient
                    .createBrowser(basePage(origin), CefRendering.CefRenderingWithHandler(NoPaint(), JPanel()), false)
                    .apply { createImmediately() }
            client = newClient
            browser = tab
            if (!waitForPage(tab, basePage(origin))) {
                throw IllegalStateException("the browser could not open $origin")
            }
            readHints(tab)
            generation++
        }

        /** Waits until [tab] shows a page on the site that isn't Cloudflare's check. */
        private suspend fun waitForPage(
            tab: CefBrowser,
            what: String,
        ): Boolean {
            val deadline = now() + PAGE_TIMEOUT.inWholeMilliseconds
            var last: String? = null
            while (now() < deadline) {
                last = runCatching { tab.evaluate(pageStateScript(origin), awaitPromise = false)?.jsonPrimitive?.contentOrNull }.getOrNull()
                if (last == "ready") return true
                delay(250.milliseconds)
            }
            logger.debug { "The server's browser did not get to $what (last state: $last)" }
            return false
        }

        private suspend fun readHints(tab: CefBrowser) {
            try {
                val value = tab.evaluate(HINTS_SCRIPT, awaitPromise = false) as? JsonObject ?: return
                val brands = value["brands"]?.jsonPrimitive?.contentOrNull ?: return
                ClearanceAgents.rememberBrowserHints(
                    ClearanceAgents.BrowserHints(
                        userAgent = value["ua"]?.jsonPrimitive?.contentOrNull ?: return,
                        brands = brands,
                        mobile = value["mobile"]?.jsonPrimitive?.contentOrNull ?: return,
                        platform = value["platform"]?.jsonPrimitive?.contentOrNull ?: return,
                    ),
                )
            } catch (e: Exception) {
                logger.debug(e) { "Could not read the browser's client hints" }
            }
        }

        suspend fun fetch(request: Request): FetchResult {
            val tab = browser ?: throw IllegalStateException("the browser page for $origin is closed")
            val dropped = request.headers.names().filter { !passesThroughFetch(it) }
            if (dropped.isNotEmpty()) logger.trace { "Not sent by the browser to ${request.url.host}: ${dropped.joinToString()}" }
            val value =
                withTimeout(FETCH_TIMEOUT) {
                    tab.evaluate(fetchScript(request, FETCH_TIMEOUT), awaitPromise = true)
                } as? JsonObject ?: throw IllegalStateException("the browser gave no answer")
            val response = buildResponse(request, value)
            return FetchResult(response, isChallengeResponse(response))
        }

        fun close() {
            browser?.let { runCatching { it.dispose() } }
            client?.let { runCatching { it.dispose() } }
            browser = null
            client = null
        }
    }

    /** Evaluates [script] in [this] tab's page and returns its value, waiting for a promise when [awaitPromise]. */
    private suspend fun CefBrowser.evaluate(
        script: String,
        awaitPromise: Boolean,
    ): JsonElement? {
        val params =
            buildJsonObject {
                put("expression", script)
                put("returnByValue", true)
                put("awaitPromise", awaitPromise)
            }
        val tools = devToolsClient ?: return null
        val result = Json.parseToJsonElement(tools.executeDevToolsMethod("Runtime.evaluate", params.toString()).await()).jsonObject
        result["exceptionDetails"]?.let { details ->
            val text =
                details.jsonObject["exception"]
                    ?.jsonObject
                    ?.get("description")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?: details.jsonObject["text"]?.jsonPrimitive?.contentOrNull
            throw IllegalStateException(text?.lineSequence()?.firstOrNull() ?: "script failed")
        }
        return result["result"]?.jsonObject?.get("value")
    }

    internal fun pageStateScript(origin: String) =
        """
        (() => {
          if (location.origin !== ${Json.encodeToString(origin)}) return 'away';
          if (document.readyState === 'loading') return 'loading';
          if (window._cf_chl_opt || document.title === 'Just a moment...' ||
              document.querySelector('#challenge-form, #challenge-stage, #cf-challenge-running')) return 'challenge';
          return 'ready';
        })()
        """.trimIndent()

    private val HINTS_SCRIPT =
        """
        (() => {
          const d = navigator.userAgentData;
          if (!d) return null;
          return {
            ua: navigator.userAgent,
            brands: d.brands.map(b => '"' + b.brand + '";v="' + b.version + '"').join(', '),
            mobile: d.mobile ? '?1' : '?0',
            platform: '"' + d.platform + '"',
          };
        })()
        """.trimIndent()

    /** Headers fetch() can't set (the browser sets its own) or that would be wrong after the browser decodes the body. */
    private val NOT_PASSED =
        setOf(
            "host",
            "connection",
            "content-length",
            "cookie",
            "cookie2",
            "accept-encoding",
            "accept-charset",
            "user-agent",
            "origin",
            "referer",
            "keep-alive",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "via",
            "expect",
            "date",
            "dnt",
            "access-control-request-headers",
            "access-control-request-method",
        )

    internal fun passesThroughFetch(name: String): Boolean {
        val lower = name.lowercase()
        return lower !in NOT_PASSED && !lower.startsWith("proxy-") && !lower.startsWith("sec-")
    }

    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    internal fun fetchScript(
        request: Request,
        timeout: Duration,
    ): String {
        val body =
            request.body?.let { requestBody ->
                Buffer().also { requestBody.writeTo(it) }.readByteArray()
            }
        val origin = originOf(request.url)
        val referrer = request.header("Referer")?.takeIf { it.toHttpUrlOrNull()?.let(::originOf) == origin }
        val options =
            buildJsonObject {
                put("url", request.url.toString())
                put("method", request.method)
                put(
                    "headers",
                    buildJsonArray {
                        request.headers
                            .filter { (name, _) -> passesThroughFetch(name) }
                            .forEach { (name, value) ->
                                add(
                                    buildJsonArray {
                                        add(JsonPrimitive(name))
                                        add(JsonPrimitive(value))
                                    },
                                )
                            }
                    },
                )
                put(
                    "body",
                    if (body == null || request.method == "GET" ||
                        request.method == "HEAD"
                    ) {
                        JsonNull
                    } else {
                        JsonPrimitive(Base64.encode(body))
                    },
                )
                put("referrer", referrer?.let(::JsonPrimitive) ?: JsonNull)
                put("timeout", timeout.inWholeMilliseconds)
            }
        return """
            (async (o) => {
              const init = { method: o.method, headers: o.headers, credentials: 'include', cache: 'no-store', redirect: 'follow' };
              if (o.referrer) { init.referrer = o.referrer; init.referrerPolicy = 'unsafe-url'; }
              if (o.body !== null) init.body = Uint8Array.from(atob(o.body), c => c.charCodeAt(0));
              const abort = new AbortController();
              const timer = setTimeout(() => abort.abort(), o.timeout);
              init.signal = abort.signal;
              try {
                const r = await fetch(o.url, init);
                const blob = await r.blob();
                const data = await new Promise((resolve, reject) => {
                  const reader = new FileReader();
                  reader.onload = () => resolve(reader.result.slice(reader.result.indexOf(',') + 1));
                  reader.onerror = () => reject(reader.error);
                  reader.readAsDataURL(blob);
                });
                return { status: r.status, statusText: r.statusText, url: r.url, redirected: r.redirected, headers: [...r.headers], body: data };
              } finally {
                clearTimeout(timer);
              }
            })(${Json.encodeToString(JsonObject.serializer(), options)})
            """.trimIndent()
    }

    /** Builds the response the extension sees from the browser's answer. */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    internal fun buildResponse(
        request: Request,
        value: JsonObject,
    ): Response {
        val status = value["status"]?.jsonPrimitive?.intOrNull ?: throw IllegalStateException("the browser gave no status")
        if (status == 0) throw IllegalStateException("the browser's fetch was refused (status 0)")
        val finalUrl = value["url"]?.jsonPrimitive?.contentOrNull?.toHttpUrlOrNull()
        if (value["redirected"]?.jsonPrimitive?.booleanOrNull == true &&
            finalUrl != null &&
            finalUrl != request.url &&
            (request.method == "GET" || request.method == "HEAD")
        ) {
            // the browser followed a redirect; hand it to OkHttp to follow too, so the extension sees where it ended up
            return Response
                .Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(307)
                .message("Temporary Redirect")
                .header("Location", finalUrl.toString())
                .header(VIA_HEADER, "browser")
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        val headers =
            Headers
                .Builder()
                .apply {
                    value["headers"]?.jsonArray?.forEach { pair ->
                        val name = pair.jsonArray[0].jsonPrimitive.content
                        if (name.lowercase() !in DECODED_HEADERS) addUnsafeNonAscii(name, pair.jsonArray[1].jsonPrimitive.content)
                    }
                }.build()
        val bytes = Base64.decode(value["body"]?.jsonPrimitive?.contentOrNull.orEmpty())
        return Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message(value["statusText"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .headers(headers)
            .header(VIA_HEADER, "browser")
            .body(bytes.toResponseBody(headers["Content-Type"]?.toMediaTypeOrNull()))
            .sentRequestAtMillis(System.currentTimeMillis())
            .receivedResponseAtMillis(System.currentTimeMillis())
            .build()
    }

    /** The browser already undid these: the body arrives decoded and whole. */
    private val DECODED_HEADERS = setOf("content-encoding", "content-length", "transfer-encoding")

    /** Marks a response that came through the server's browser. */
    const val VIA_HEADER = "X-Akatsuki-Via"
}
