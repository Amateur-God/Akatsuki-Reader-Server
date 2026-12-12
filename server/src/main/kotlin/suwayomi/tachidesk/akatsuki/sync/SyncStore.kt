package suwayomi.tachidesk.akatsuki.sync

/*
 * Akatsuki fork additions: the synced library as items, in an H2 database of its own (<data>/akatsuki-sync/store).
 *
 * Kept apart from the server's database so upstream migrations never meet it. Every change to the store gets the
 * next sequence number; a device's cursor is the sequence it last saw, so "what changed since" is a range query.
 * Not thread-safe: SyncV2 calls it under one lock.
 */

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

class SyncStore(
    dir: File,
) : AutoCloseable {
    private val conn: Connection

    init {
        dir.mkdirs()
        Class.forName("org.h2.Driver")
        conn = DriverManager.getConnection("jdbc:h2:${File(dir, "store").absolutePath};AUTO_SERVER=FALSE", "sa", "")
        conn.createStatement().use { st ->
            st.execute(
                """
                CREATE TABLE IF NOT EXISTS sync_item (
                    kind VARCHAR(32) NOT NULL,
                    item_key VARCHAR NOT NULL,
                    parent_key VARCHAR NOT NULL,
                    name VARCHAR NOT NULL,
                    version BIGINT NOT NULL,
                    modified_at BIGINT NOT NULL,
                    deleted BOOLEAN NOT NULL,
                    refs VARCHAR NOT NULL,
                    payload BLOB NOT NULL,
                    seq BIGINT NOT NULL,
                    origin_device VARCHAR NOT NULL,
                    PRIMARY KEY (kind, item_key)
                )
                """.trimIndent(),
            )
            st.execute("CREATE INDEX IF NOT EXISTS sync_item_seq ON sync_item(seq)")
            st.execute("CREATE INDEX IF NOT EXISTS sync_item_parent ON sync_item(parent_key)")
            st.execute(
                "CREATE TABLE IF NOT EXISTS sync_state (id INT PRIMARY KEY, seq BIGINT NOT NULL, " +
                    "legacy_etag VARCHAR, legacy_seq BIGINT)",
            )
            st.execute("MERGE INTO sync_state (id, seq) KEY (id) SELECT 1, 0 WHERE NOT EXISTS (SELECT 1 FROM sync_state)")
        }
        conn.autoCommit = false
        conn.commit()
    }

    override fun close() = conn.close()

    // ------------------------------------------------------------------ state

    fun seq(): Long = conn.prepareStatement("SELECT seq FROM sync_state WHERE id = 1").use { it.single { getLong(1) } } ?: 0L

    fun isEmpty(): Boolean = conn.prepareStatement("SELECT 1 FROM sync_item LIMIT 1").use { st -> st.executeQuery().use { !it.next() } }

    /** The v1 ETag of a backup imported from the v1 store, and the sequence it became; an old device may still send it. */
    fun legacy(): Pair<String, Long>? =
        conn.prepareStatement("SELECT legacy_etag, legacy_seq FROM sync_state WHERE id = 1").use { st ->
            st.single { getString(1)?.let { it to getLong(2) } }
        }

    fun setLegacy(
        etag: String,
        seq: Long,
    ) {
        conn.prepareStatement("UPDATE sync_state SET legacy_etag = ?, legacy_seq = ? WHERE id = 1").use {
            it.setString(1, etag)
            it.setLong(2, seq)
            it.executeUpdate()
        }
        conn.commit()
    }

    // ------------------------------------------------------------------ reads

    private val columns = "kind, item_key, parent_key, name, version, modified_at, deleted, refs, payload, seq, origin_device"

    private fun ResultSet.item(): SyncItem? {
        val kind = SyncKind.of(getString(1)) ?: return null
        return SyncItem(
            kind = kind,
            key = getString(2),
            parentKey = getString(3),
            name = getString(4),
            version = getLong(5),
            modifiedAt = getLong(6),
            deleted = getBoolean(7),
            refs = getString(8).split(REF_SEP).filter { it.isNotEmpty() }.toMutableList(),
            payload = getBytes(9),
            seq = getLong(10),
            originDevice = getString(11),
        )
    }

    private fun query(
        sql: String,
        bind: java.sql.PreparedStatement.() -> Unit = {},
    ): List<SyncItem> =
        conn.prepareStatement(sql).use { st ->
            st.bind()
            st.executeQuery().use { rs ->
                val out = ArrayList<SyncItem>()
                while (rs.next()) rs.item()?.let { out += it }
                out
            }
        }

    fun get(
        kind: SyncKind,
        key: String,
    ): SyncItem? =
        query("SELECT $columns FROM sync_item WHERE kind = ? AND item_key = ?") {
            setString(1, kind.id)
            setString(2, key)
        }.firstOrNull()

    fun all(): List<SyncItem> = query("SELECT $columns FROM sync_item")

    fun categories(): List<SyncItem> = query("SELECT $columns FROM sync_item WHERE kind = ?") { setString(1, SyncKind.CATEGORY.id) }

    /** Items changed after [seq], and every category (a device on v2 drops categories missing from an answer). */
    fun since(seq: Long): List<SyncItem> =
        query("SELECT $columns FROM sync_item WHERE seq > ? OR kind = ?") {
            setLong(1, seq)
            setString(2, SyncKind.CATEGORY.id)
        }

    fun byKeys(
        kind: SyncKind,
        keys: Collection<String>,
    ): List<SyncItem> =
        keys.distinct().chunked(500).flatMap { chunk ->
            query("SELECT $columns FROM sync_item WHERE kind = ? AND item_key IN (${chunk.joinToString(",") { "?" }})") {
                setString(1, kind.id)
                chunk.forEachIndexed { i, key -> setString(i + 2, key) }
            }
        }

    /** The chapters and history of the given manga. */
    fun childrenOf(mangaKeys: Collection<String>): List<SyncItem> =
        mangaKeys.distinct().chunked(500).flatMap { chunk ->
            query(
                "SELECT $columns FROM sync_item WHERE kind IN (?, ?) AND parent_key IN (${chunk.joinToString(",") { "?" }})",
            ) {
                setString(1, SyncKind.CHAPTER.id)
                setString(2, SyncKind.HISTORY.id)
                chunk.forEachIndexed { i, key -> setString(i + 3, key) }
            }
        }

    // ------------------------------------------------------------------ writes

    /** Writes a merge result as one new sequence number. Returns the sequence afterwards. */
    fun apply(
        res: SyncMergeResult,
        device: String,
        now: Long = System.currentTimeMillis() / 1000,
    ): Long {
        val seq = seq()
        if (res.writes.isEmpty() && res.tombstones.isEmpty()) return seq
        val newSeq = seq + 1
        try {
            var applied = false
            if (res.writes.isNotEmpty()) {
                conn
                    .prepareStatement(
                        "MERGE INTO sync_item ($columns) KEY (kind, item_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    ).use { st ->
                        for ((i, it) in res.writes.withIndex()) {
                            st.setString(1, it.kind.id)
                            st.setString(2, it.key)
                            st.setString(3, it.parentKey)
                            st.setString(4, it.name)
                            st.setLong(5, it.version)
                            st.setLong(6, it.modifiedAt)
                            st.setBoolean(7, false)
                            st.setString(8, it.refs.joinToString(REF_SEP))
                            st.setBytes(9, it.payload)
                            st.setLong(10, newSeq)
                            st.setString(11, device)
                            st.addBatch()
                            if (i % 1000 == 999) st.executeBatch()
                        }
                        st.executeBatch()
                    }
                applied = true
            }
            conn
                .prepareStatement(
                    "UPDATE sync_item SET deleted = TRUE, modified_at = ?, seq = ?, origin_device = ? " +
                        "WHERE kind = ? AND item_key = ? AND deleted = FALSE",
                ).use { st ->
                    for (tb in res.tombstones) {
                        val at = if (tb.at == 0L) now else minOf(tb.at, now)
                        st.setLong(1, at)
                        st.setLong(2, newSeq)
                        st.setString(3, device)
                        st.setString(4, tb.kind.id)
                        st.setString(5, tb.key)
                        if (st.executeUpdate() > 0) applied = true
                    }
                }
            if (!applied) {
                conn.rollback()
                return seq
            }
            conn.prepareStatement("UPDATE sync_state SET seq = ? WHERE id = 1").use {
                it.setLong(1, newSeq)
                it.executeUpdate()
            }
            conn.commit()
            return newSeq
        } catch (e: Exception) {
            conn.rollback()
            throw e
        }
    }

    /** Loads the stored items an upload is merged against: all of them for a big upload, else one by one. */
    fun lookupFor(items: List<SyncItem>): SyncLookup {
        val preloaded: Map<Pair<SyncKind, String>, SyncItem>? =
            if (items.size > PRELOAD_THRESHOLD) all().associateBy { it.kind to it.key } else null
        val categories by lazy { categories() }
        return object : SyncLookup {
            private val cache = HashMap<Pair<SyncKind, String>, SyncItem?>()

            override fun get(
                kind: SyncKind,
                key: String,
            ): SyncItem? =
                preloaded?.get(kind to key)
                    ?: if (preloaded != null) null else cache.getOrPut(kind to key) { this@SyncStore.get(kind, key) }

            override fun liveCategoryByName(name: String): SyncItem? = categories.firstOrNull { !it.deleted && it.name == name }
        }
    }

    private fun <T> java.sql.PreparedStatement.single(read: ResultSet.() -> T): T? =
        executeQuery().use { rs -> if (rs.next()) rs.read() else null }

    private companion object {
        const val REF_SEP = "\u001e"
        const val PRELOAD_THRESHOLD = 2000
    }
}
