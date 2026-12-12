package suwayomi.tachidesk.akatsuki.sync

/*
 * Akatsuki fork additions: the server is a SyncYomi host for the app's built-in "SyncYomi" sync.
 *
 * Implements SyncYomi's protocol v1, which is all the app needs: one library backup is stored, every device downloads
 * it, merges its own library in and uploads the result. The ETag makes an upload fail with 412 when another device
 * uploaded in between, so nothing is overwritten; the app merges again on its next sync.
 *
 *   GET  /api/sync/content   200 + ETag + backup, 304 when If-None-Match matches, 404 when nothing is stored yet
 *   PUT  /api/sync/content   stores the (gzip) backup; 412 when If-Match is not the stored ETag
 *   POST /api/sync/event     sync progress reports from the app, logged
 *
 * The protocol v2 endpoints answer 404, so the app uses v1. Requests carry the server's sync API key in X-API-Token
 * instead of the server login.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.apibuilder.ApiBuilder.get
import io.javalin.apibuilder.ApiBuilder.path
import io.javalin.apibuilder.ApiBuilder.post
import io.javalin.apibuilder.ApiBuilder.put
import io.javalin.http.Context
import io.javalin.http.HttpStatus
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

    /** The stored backup's ETag, or null when nothing is stored. */
    fun currentEtag(): String? =
        synchronized(lock) {
            if (!dataFile.exists()) return null
            etagFile
                .takeIf { it.exists() }
                ?.readText()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }

    sealed interface PutResult {
        data class Stored(
            val etag: String,
        ) : PutResult

        data object Conflict : PutResult
    }

    /**
     * Stores [backup] unless [ifMatch] names an ETag that is no longer current. A missing If-Match overwrites: the app
     * sends none when there is nothing on the server or the stored backup could not be read.
     */
    fun store(
        backup: ByteArray,
        ifMatch: String?,
    ): PutResult =
        synchronized(lock) {
            val current = currentEtag()
            if (!ifMatch.isNullOrEmpty() && ifMatch != "*" && ifMatch != current) return PutResult.Conflict
            val etag = etagOf(backup)
            dir.mkdirs()
            val tmp = File(dir, "backup.pb.tmp")
            tmp.writeBytes(backup)
            Files.move(tmp.toPath(), dataFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            etagFile.writeText(etag)
            PutResult.Stored(etag)
        }

    fun load(): Pair<ByteArray, String>? =
        synchronized(lock) {
            val etag = currentEtag() ?: return null
            dataFile.readBytes() to etag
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
        }
    }

    private fun authorized(ctx: Context): Boolean {
        if (keyMatches(ctx.header("X-API-Token"), apiKey())) return true
        ctx.status(HttpStatus.UNAUTHORIZED).result("Wrong sync API key. Set it up again from the Akatsuki Server settings.")
        return false
    }

    private fun device(ctx: Context) = ctx.header("X-Device-Name") ?: ctx.header("X-Device-ID") ?: "a device"

    private fun getContent(ctx: Context) {
        if (!authorized(ctx)) return
        val stored = load()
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
        when (val result = store(body, ctx.header("If-Match"))) {
            is PutResult.Stored -> {
                logger.info { "Synced library from ${device(ctx)} (${body.size / 1024} KiB)" }
                ctx.header("ETag", result.etag).status(HttpStatus.OK)
            }

            PutResult.Conflict -> {
                ctx.status(HttpStatus.PRECONDITION_FAILED).result("Another device synced first; sync again")
            }
        }
    }

    private fun event(ctx: Context) {
        if (!authorized(ctx)) return
        logger.debug { "Sync event from ${device(ctx)}: ${ctx.body().take(500)}" }
        ctx.status(HttpStatus.OK)
    }
}
