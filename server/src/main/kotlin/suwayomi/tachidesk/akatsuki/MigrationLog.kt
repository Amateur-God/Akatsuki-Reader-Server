package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork addition: a log of library migrations (series moved from one source to another).
 *
 * The web UI and the app record a migration here as soon as it starts. Every other client reads the log and moves its
 * own entry across in one step (history, categories and all), instead of working it out later from two library
 * snapshots: a snapshot taken halfway through a migration has both entries, or the new one without the old one's
 * history.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File

object MigrationLog {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    data class Entry(
        /** Increases with every entry; clients ask for the entries after the last one they saw. */
        val seq: Long,
        val fromSourceId: Long,
        val fromUrl: String,
        val toSourceId: Long,
        val toUrl: String,
    )

    /** One series' location: a source and the url on it. */
    data class Place(
        val sourceId: Long,
        val url: String,
    )

    private val recordedFlow = MutableSharedFlow<Entry>(extraBufferCapacity = 256)

    /** Each entry as it is recorded, for the clients connected right now (the others read [since] when they come). */
    val recorded: SharedFlow<Entry> = recordedFlow.asSharedFlow()

    private const val MAX_ENTRIES = 2000
    private const val MAX_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000

    private val file by lazy { File(applicationDirs.dataRoot, "akatsuki-migrations.jsonl") }

    private var loaded: MutableList<Entry>? = null

    @Synchronized
    private fun entries(): MutableList<Entry> =
        loaded ?: (
            try {
                if (file.exists()) {
                    file.readLines().mapNotNull { line ->
                        runCatching { json.decodeFromString(Entry.serializer(), line) }.getOrNull()
                    }
                } else {
                    emptyList()
                }
            } catch (e: Exception) {
                logger.warn(e) { "Could not read the migration log" }
                emptyList()
            }
        ).toMutableList().also { loaded = it }

    /** Records that the series at [from] moves to [to]; returns the new entries (none when there is nothing to move). */
    @Synchronized
    fun record(
        from: Collection<Place>,
        to: Place,
        now: Long = System.currentTimeMillis(),
    ): List<Entry> {
        val list = entries()
        var seq = maxOf(now, (list.lastOrNull()?.seq ?: 0) + 1)
        val added =
            from
                .distinct()
                .filter { it != to }
                .map { Entry(seq++, it.sourceId, it.url, to.sourceId, to.url) }
        if (added.isEmpty()) return added
        list += added
        prune(list, now)
        save(list)
        added.forEach {
            logger.info { "Migration recorded: source ${it.fromSourceId} -> ${it.toSourceId} (${it.toUrl})" }
            recordedFlow.tryEmit(it)
        }
        return added
    }

    /** The entries after [after] (all of them for null), oldest first. */
    @Synchronized
    fun since(after: Long?): List<Entry> = entries().filter { after == null || it.seq > after }

    internal fun prune(
        list: MutableList<Entry>,
        now: Long,
    ) {
        list.removeAll { now - it.seq > MAX_AGE_MILLIS }
        while (list.size > MAX_ENTRIES) list.removeAt(0)
    }

    private fun save(list: List<Entry>) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(list.joinToString("") { json.encodeToString(Entry.serializer(), it) + "\n" })
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (e: Exception) {
            logger.warn(e) { "Could not save the migration log" }
        }
    }

    /** For tests. */
    @Synchronized
    internal fun useInMemory(entries: List<Entry>) {
        loaded = entries.toMutableList()
    }
}
