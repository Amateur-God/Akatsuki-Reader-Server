package suwayomi.tachidesk.akatsuki.sync

/*
 * Akatsuki fork additions: the server is a SyncYomi host for the app's built-in "SyncYomi" sync.
 *
 * Implements SyncYomi's protocols v1 and v2 over one library store (SyncV2):
 *
 *   GET  /api/sync/content           v1: the library + ETag; 304 when If-None-Match matches; 404 when nothing is stored
 *   PUT  /api/sync/content           v1: replaces the library (gzip backup); 412 when If-Match is stale
 *   POST /api/sync/event             sync progress reports from the app, logged
 *   GET  /api/sync/v2/capabilities   {"version":2,...}
 *   POST /api/sync/v2/merge          v2: merges a delta, answers with what the device is missing (X-Sync-Cursor)
 *   POST /api/sync/v2/deletions      v2: {"deletedChapters":[keys]}
 *   GET  /api/sync/v2/snapshot       v2: the whole library
 *
 * Requests carry the server's sync API key in X-API-Token instead of the server login.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.apibuilder.ApiBuilder.get
import io.javalin.apibuilder.ApiBuilder.path
import io.javalin.apibuilder.ApiBuilder.post
import io.javalin.apibuilder.ApiBuilder.put
import io.javalin.http.Context
import io.javalin.http.HttpStatus
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream

object SyncHost {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()

    private val dir by lazy { File(applicationDirs.dataRoot, "akatsuki-sync") }
    private val dataFile by lazy { File(dir, "backup.pb") }
    private val etagFile by lazy { File(dir, "etag") }
    private val keyFile by lazy { File(dir, "api-key") }

    /** Largest backup accepted, uncompressed. */
    private const val MAX_BACKUP_BYTES = 1L shl 30

    private val lock = Any()

    // ------------------------------------------------------------------ API key

    /** The API key devices use for sync. Made on first use. */
    fun apiKey(): String =
        synchronized(lock) {
            keyFile
                .takeIf { it.exists() }
                ?.readText()
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: newKey()
        }

    /** Replaces the API key: devices using the old one stop syncing until they get the new one. */
    fun resetApiKey(): String = synchronized(lock) { newKey() }

    private fun newKey(): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        dir.mkdirs()
        keyFile.writeText(key)
        keyFile.setReadable(false, false)
        keyFile.setReadable(true, true)
        logger.info { "Made a new sync API key" }
        return key
    }

    internal fun keyMatches(
        given: String?,
        expected: String,
    ): Boolean =
        given != null &&
            MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))

    // ------------------------------------------------------------------ storage

    /** The library as sync items; a v1 backup stored before this server had v2 is imported once. */
    val sync: SyncV2 by lazy {
        val store = SyncStore(dir)
        val v2 = SyncV2(store)
        val legacyEtag = etagFile.takeIf { it.exists() }?.readText()?.trim()
        if (store.isEmpty() && dataFile.exists() && !legacyEtag.isNullOrEmpty()) {
            try {
                val seq = v2.replace("import", dataFile.readBytes())
                store.setLegacy(legacyEtag, seq)
                logger.info { "Imported the synced library into the v2 store" }
            } catch (e: Exception) {
                logger.error(e) { "Could not import the synced library ${dataFile.absolutePath}" }
            }
        }
        v2
    }

    internal fun etagOf(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return "\"" + digest.take(16).joinToString("") { "%02x".format(it) } + "\""
    }

    /** The request body, inflated when it is gzip (the app always gzips; some proxies inflate it on the way). */
    internal fun readBody(input: InputStream): ByteArray {
        val raw = input.readLimited(MAX_BACKUP_BYTES)
        val gzip = raw.size >= 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()
        return if (gzip) GZIPInputStream(ByteArrayInputStream(raw)).readLimited(MAX_BACKUP_BYTES) else raw
    }

    private fun InputStream.readLimited(limit: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw IllegalArgumentException("The backup is larger than ${limit shr 20} MiB")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ HTTP

    fun defineEndpoints() {
        path("sync") {
            get("content", ::getContent)
            put("content", ::putContent)
            post("event", ::event)
            path("v2") {
                get("capabilities", ::capabilities)
                post("merge", ::merge)
                post("deletions", ::deletions)
                get("snapshot", ::snapshot)
            }
        }
    }

    private fun authorized(ctx: Context): Boolean {
        if (keyMatches(ctx.header("X-API-Token"), apiKey())) return true
        ctx.status(HttpStatus.UNAUTHORIZED).result("Wrong sync API key. Set it up again from the Akatsuki Server settings.")
        return false
    }

    private fun device(ctx: Context) = ctx.header("X-Device-Name") ?: ctx.header("X-Device-ID") ?: "a device"

    /** Who made a change, so a device is not sent its own changes back. */
    private fun deviceId(ctx: Context) =
        ctx.header("X-Device-ID")?.takeIf { it.isNotBlank() } ?: ctx.header("X-Device-Name")?.takeIf { it.isNotBlank() } ?: "unknown"

    private fun capabilities(ctx: Context) {
        if (!authorized(ctx)) return
        ctx.json(
            mapOf(
                "version" to 2,
                "merge" to "/api/sync/v2/merge",
                "deletions" to "/api/sync/v2/deletions",
                "snapshot" to "/api/sync/v2/snapshot",
            ),
        )
    }

    private fun merge(ctx: Context) {
        if (!authorized(ctx)) return
        val body =
            try {
                readBody(ctx.bodyInputStream())
            } catch (e: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).result(e.message ?: "Could not read the backup")
                return
            }
        val answer =
            try {
                synchronized(lock) {
                    sync.merge(
                        device = deviceId(ctx),
                        upload = body,
                        cursor = ctx.header("X-Sync-Cursor")?.trim()?.toLongOrNull() ?: 0L,
                        full = ctx.header("X-Sync-Full")?.trim().toBoolean(),
                        deletedCategoryUids =
                            ctx
                                .header("X-Sync-Deleted-Categories")
                                ?.split(',')
                                ?.map { it.trim() }
                                ?.filter { it.isNotEmpty() }
                                .orEmpty(),
                    )
                }
            } catch (e: ProtoWire.ProtoException) {
                ctx.status(HttpStatus.BAD_REQUEST).result("Not a backup: ${e.message}")
                return
            }
        logger.info {
            "Sync v2 with ${device(ctx)}: ${body.size / 1024} KiB in, ${answer.backup.size / 1024} KiB out, " +
                "cursor ${answer.cursor}, changed ${answer.changed}"
        }
        ctx.header("X-Sync-Cursor", answer.cursor.toString())
        ctx.header("X-Sync-Changed", answer.changed.toString())
        if (answer.fullRequested) ctx.header("X-Sync-Full-Requested", "true")
        ctx.header("ETag", "\"seq=${answer.cursor}\"")
        ctx.contentType("application/octet-stream").result(answer.backup)
    }

    private fun deletions(ctx: Context) {
        if (!authorized(ctx)) return
        val tombstones =
            try {
                parseDeletions(ctx.body())
            } catch (e: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).result("Not a deletion list: ${e.message}")
                return
            }
        val applied = synchronized(lock) { sync.delete(deviceId(ctx), tombstones) }
        ctx.json(mapOf("acknowledged" to tombstones.size, "applied" to applied))
    }

    internal fun parseDeletions(body: String): List<SyncTombstone> {
        val root = Json.parseToJsonElement(body).jsonObject
        val out = ArrayList<SyncTombstone>()
        root["deletedChapters"]?.jsonArray?.forEach { out += SyncTombstone(SyncKind.CHAPTER, it.jsonPrimitive.content) }
        root["deletedCategories"]?.jsonArray?.forEach { out += SyncTombstone(SyncKind.CATEGORY, "uid:${it.jsonPrimitive.content}") }
        root["items"]?.jsonArray?.forEach { el ->
            val o = el.jsonObject
            val kind = o["kind"]?.jsonPrimitive?.content?.let { SyncKind.of(it) } ?: return@forEach
            val key = o["key"]?.jsonPrimitive?.content ?: return@forEach
            val at = o["deletedAt"]?.jsonPrimitive?.longOrNull ?: 0L
            out += SyncTombstone(kind, key, at)
        }
        return out
    }

    private fun snapshot(ctx: Context) {
        if (!authorized(ctx)) return
        val (bytes, seq) = synchronized(lock) { sync.snapshot() }
        ctx.header("X-Sync-Cursor", seq.toString())
        ctx.header("ETag", "\"seq=$seq\"")
        ctx.contentType("application/octet-stream").result(bytes)
    }

    private fun getContent(ctx: Context) {
        if (!authorized(ctx)) return
        val stored = synchronized(lock) { sync.v1Load() }
        if (stored == null) {
            ctx.status(HttpStatus.NOT_FOUND).result("Nothing synced yet")
            return
        }
        val (bytes, etag) = stored
        ctx.header("ETag", etag)
        if (ctx.header("If-None-Match") == etag) {
            ctx.status(HttpStatus.NOT_MODIFIED)
            return
        }
        ctx.contentType("application/octet-stream").result(bytes)
    }

    private fun putContent(ctx: Context) {
        if (!authorized(ctx)) return
        val body =
            try {
                readBody(ctx.bodyInputStream())
            } catch (e: Exception) {
                logger.warn { "Sync upload from ${device(ctx)} rejected: ${e.message}" }
                ctx.status(HttpStatus.BAD_REQUEST).result(e.message ?: "Could not read the backup")
                return
            }
        if (body.isEmpty()) {
            ctx.status(HttpStatus.BAD_REQUEST).result("Empty backup")
            return
        }
        val etag =
            try {
                synchronized(lock) { sync.v1Store(deviceId(ctx), body, ctx.header("If-Match")) }
            } catch (e: ProtoWire.ProtoException) {
                ctx.status(HttpStatus.BAD_REQUEST).result("Not a backup: ${e.message}")
                return
            }
        if (etag == null) {
            ctx.status(HttpStatus.PRECONDITION_FAILED).result("Another device synced first; sync again")
        } else {
            logger.info { "Synced library from ${device(ctx)} (${body.size / 1024} KiB)" }
            ctx.header("ETag", etag).status(HttpStatus.OK)
        }
    }

    private fun event(ctx: Context) {
        if (!authorized(ctx)) return
        logger.debug { "Sync event from ${device(ctx)}: ${ctx.body().take(500)}" }
        ctx.status(HttpStatus.OK)
    }
}
