package suwayomi.tachidesk.akatsuki.sync

/*
 * Akatsuki fork additions: a library backup as separate sync items, after SyncYomi's protocol v2.
 *
 * A backup is split into items (a manga, each of its chapters and history entries, each category, each preference
 * and so on), each with a key, a version and a modified time. The server merges items one by one and renders a backup
 * from any set of them. Field numbers follow the app's backup models (eu.kanade.tachiyomi.data.backup.models).
 */

import suwayomi.tachidesk.akatsuki.sync.ProtoWire.long
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.longs
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.messages
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.string
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.without

enum class SyncKind(
    val id: String,
) {
    MANGA("manga"),
    CHAPTER("chapter"),
    CATEGORY("category"),
    HISTORY("history"),
    SOURCE("source"),
    APP_PREF("app_pref"),
    SOURCE_PREF("source_pref"),
    EXT_STORE("ext_store"),
    SAVED_SEARCH("saved_search"),

    /** Every top-level backup field sync has no item kind for (feeds and future fields), as one item. */
    EXTRA("extra"),
    ;

    /** Merged by comparing contents: the newest upload wins. */
    val isSection get() = this in setOf(SOURCE, APP_PREF, SOURCE_PREF, EXT_STORE, SAVED_SEARCH, EXTRA)

    companion object {
        fun of(id: String) = entries.firstOrNull { it.id == id }
    }
}

data class SyncItem(
    val kind: SyncKind,
    var key: String,
    /** chapter and history: the manga key; source preference: the source key. */
    val parentKey: String = "",
    /** category: its name, for matching a category the other device knows under another key. */
    val name: String = "",
    val version: Long = 0,
    val modifiedAt: Long = 0,
    val deleted: Boolean = false,
    /** manga: the keys of its categories. */
    val refs: MutableList<String> = mutableListOf(),
    val payload: ByteArray = ByteArray(0),
    val seq: Long = 0,
    val originDevice: String = "",
) {
    override fun equals(other: Any?) = other is SyncItem && other.kind == kind && other.key == key

    override fun hashCode() = kind.hashCode() * 31 + key.hashCode()
}

object SyncItems {
    private const val KEY_SEP = "\u001f"

    // Backup
    private const val B_MANGA = 1
    private const val B_CATEGORY = 2
    private const val B_SOURCE = 101
    private const val B_PREF = 104
    private const val B_SOURCE_PREF = 105
    private const val B_EXT_STORE = 106
    private const val B_SAVED_SEARCH = 600
    private val backupKnown = setOf(B_MANGA, B_CATEGORY, B_SOURCE, B_PREF, B_SOURCE_PREF, B_EXT_STORE, B_SAVED_SEARCH)

    // BackupManga
    private const val M_SOURCE = 1
    private const val M_URL = 2
    private const val M_CHAPTERS = 16
    private const val M_CATEGORIES = 17
    private const val M_HISTORY = 104
    private const val M_LAST_MODIFIED = 106
    private const val M_FAVORITE_MODIFIED = 107
    private const val M_VERSION = 109

    // BackupChapter
    private const val C_URL = 1
    private const val C_SOURCE_ORDER = 10
    private const val C_LAST_MODIFIED = 11
    private const val C_VERSION = 12

    // BackupCategory
    private const val CAT_NAME = 1
    private const val CAT_ORDER = 2
    private const val CAT_VERSION = 601
    private const val CAT_UID = 602
    private const val CAT_LAST_MODIFIED = 603

    // BackupHistory
    private const val H_URL = 1
    private const val H_LAST_READ = 2

    // Others
    private const val SOURCE_ID = 2
    private const val PREF_KEY = 1
    private const val SP_SOURCE_KEY = 1
    private const val SP_PREFS = 2
    private const val EXT_INDEX_URL = 1
    private const val SS_NAME = 1
    private const val SS_SOURCE = 4

    /** history.lastRead is in milliseconds, every other synced time in seconds. */
    fun normalizeTimestamp(ts: Long) = if (ts >= 100_000_000_000L) ts / 1000 else ts

    fun mangaKey(
        source: Long,
        url: String,
    ) = "$source|$url"

    fun chapterKey(
        mangaKey: String,
        url: String,
    ) = mangaKey + KEY_SEP + url

    private fun categoryKey(
        uid: Long,
        name: String,
    ) = if (uid != 0L) "uid:$uid" else "name:$name"

    // ------------------------------------------------------------------ split

    fun split(backup: ByteArray): List<SyncItem> {
        val top = ProtoWire.parse(backup)
        val items = ArrayList<SyncItem>()

        val orderToKey = HashMap<Long, String>()
        for (raw in top.messages(B_CATEGORY)) {
            val c = ProtoWire.parse(raw)
            val key = categoryKey(c.long(CAT_UID), c.string(CAT_NAME))
            orderToKey[c.long(CAT_ORDER)] = key
            items +=
                SyncItem(
                    SyncKind.CATEGORY,
                    key,
                    name = c.string(CAT_NAME),
                    version = c.long(CAT_VERSION),
                    modifiedAt = c.long(CAT_LAST_MODIFIED),
                    payload = raw,
                )
        }

        for (raw in top.messages(B_MANGA)) {
            val m = ProtoWire.parse(raw)
            val url = m.string(M_URL)
            if (url.isEmpty()) continue
            val key = mangaKey(m.long(M_SOURCE), url)
            val refs = m.longs(M_CATEGORIES).mapNotNullTo(mutableListOf()) { orderToKey[it] }
            items +=
                SyncItem(
                    SyncKind.MANGA,
                    key,
                    version = m.long(M_VERSION),
                    modifiedAt = m.long(M_LAST_MODIFIED),
                    refs = refs,
                    payload = ProtoWire.encode(m.without(M_CHAPTERS, M_HISTORY, M_CATEGORIES)),
                )
            for (chRaw in m.messages(M_CHAPTERS)) {
                val ch = ProtoWire.parse(chRaw)
                val chUrl = ch.string(C_URL)
                if (chUrl.isEmpty()) continue
                items +=
                    SyncItem(
                        SyncKind.CHAPTER,
                        chapterKey(key, chUrl),
                        parentKey = key,
                        version = ch.long(C_VERSION),
                        modifiedAt = ch.long(C_LAST_MODIFIED),
                        payload = chRaw,
                    )
            }
            for (hRaw in m.messages(M_HISTORY)) {
                val h = ProtoWire.parse(hRaw)
                val hUrl = h.string(H_URL)
                if (hUrl.isEmpty()) continue
                items +=
                    SyncItem(
                        SyncKind.HISTORY,
                        chapterKey(key, hUrl),
                        parentKey = key,
                        modifiedAt = h.long(H_LAST_READ),
                        payload = hRaw,
                    )
            }
        }

        for (raw in top.messages(B_SOURCE)) {
            items += SyncItem(SyncKind.SOURCE, ProtoWire.parse(raw).long(SOURCE_ID).toString(), payload = raw)
        }
        for (raw in top.messages(B_PREF)) {
            items += SyncItem(SyncKind.APP_PREF, ProtoWire.parse(raw).string(PREF_KEY), payload = raw)
        }
        for (raw in top.messages(B_SOURCE_PREF)) {
            val sp = ProtoWire.parse(raw)
            val sourceKey = sp.string(SP_SOURCE_KEY)
            for (pref in sp.messages(SP_PREFS)) {
                val prefKey = ProtoWire.parse(pref).string(PREF_KEY)
                items += SyncItem(SyncKind.SOURCE_PREF, sourceKey + KEY_SEP + prefKey, parentKey = sourceKey, payload = pref)
            }
        }
        for (raw in top.messages(B_EXT_STORE)) {
            items += SyncItem(SyncKind.EXT_STORE, ProtoWire.parse(raw).string(EXT_INDEX_URL), payload = raw)
        }
        for (raw in top.messages(B_SAVED_SEARCH)) {
            val s = ProtoWire.parse(raw)
            items += SyncItem(SyncKind.SAVED_SEARCH, s.string(SS_NAME) + "|" + s.long(SS_SOURCE), payload = raw)
        }
        val extra = top.filter { it.number !in backupKnown }
        if (extra.isNotEmpty()) items += SyncItem(SyncKind.EXTRA, "extra", payload = ProtoWire.encode(extra))

        return dedupe(items)
    }

    /** Keeps one item per key: the highest version, then the newest. */
    private fun dedupe(items: List<SyncItem>): List<SyncItem> {
        val byKey = LinkedHashMap<Pair<SyncKind, String>, SyncItem>()
        for (it in items) {
            val id = it.kind to it.key
            val cur = byKey[id]
            if (cur == null ||
                it.version > cur.version ||
                (it.version == cur.version && normalizeTimestamp(it.modifiedAt) >= normalizeTimestamp(cur.modifiedAt))
            ) {
                byKey[id] = it
            }
        }
        return byKey.values.toList()
    }

    // ------------------------------------------------------------------ render

    /** A backup of [items]: deleted items are left out; chapters and history go back into their manga. */
    fun render(items: Collection<SyncItem>): ByteArray {
        val live = items.filter { !it.deleted }
        val out = ArrayList<ProtoField>()

        val categories =
            live
                .filter { it.kind == SyncKind.CATEGORY }
                .map { item ->
                    var fields = ProtoWire.parse(item.payload)
                    val uid =
                        item.key
                            .removePrefix("uid:")
                            .takeIf { item.key.startsWith("uid:") }
                            ?.toLongOrNull()
                    if (uid != null && uid != 0L && fields.long(CAT_UID) != uid) {
                        fields = fields.without(CAT_UID) + ProtoWire.varintField(CAT_UID, uid)
                    }
                    Triple(item.key, fields.long(CAT_ORDER), ProtoWire.encode(fields))
                }.sortedBy { it.second }
        val keyToOrder = categories.associate { it.first to it.second }
        categories.forEach { out += ProtoWire.messageField(B_CATEGORY, it.third) }

        val chaptersByManga = live.filter { it.kind == SyncKind.CHAPTER }.groupBy { it.parentKey }
        val historyByManga = live.filter { it.kind == SyncKind.HISTORY }.groupBy { it.parentKey }

        val mangaSources = LinkedHashSet<Long>()
        for (item in live.filter { it.kind == SyncKind.MANGA }) {
            val fields = ProtoWire.parse(item.payload).without(M_CHAPTERS, M_HISTORY, M_CATEGORIES).toMutableList()
            item.refs.mapNotNull { keyToOrder[it] }.forEach { fields += ProtoWire.varintField(M_CATEGORIES, it) }
            chaptersByManga[item.key]
                .orEmpty()
                .map { ch ->
                    val parsed = ProtoWire.parse(ch.payload)
                    Triple(parsed.long(C_SOURCE_ORDER), parsed.string(C_URL), ch.payload)
                }.sortedWith(compareBy({ it.first }, { it.second }))
                .forEach { fields += ProtoWire.messageField(M_CHAPTERS, it.third) }
            historyByManga[item.key]
                .orEmpty()
                .sortedBy { ProtoWire.parse(it.payload).string(H_URL) }
                .forEach { fields += ProtoWire.messageField(M_HISTORY, it.payload) }
            out += ProtoWire.messageField(B_MANGA, ProtoWire.encode(fields))
            mangaSources += fields.long(M_SOURCE)
        }

        val listedSources = HashSet<Long>()
        for (item in live.filter { it.kind == SyncKind.SOURCE }) {
            listedSources += ProtoWire.parse(item.payload).long(SOURCE_ID)
            out += ProtoWire.messageField(B_SOURCE, item.payload)
        }
        // every manga's source is listed, as the app needs a source entry to restore its manga
        for (source in mangaSources) {
            if (source !in listedSources) {
                out += ProtoWire.messageField(B_SOURCE, ProtoWire.encode(listOf(ProtoWire.varintField(SOURCE_ID, source))))
            }
        }
        live.filter { it.kind == SyncKind.APP_PREF }.forEach { out += ProtoWire.messageField(B_PREF, it.payload) }
        live
            .filter { it.kind == SyncKind.SOURCE_PREF }
            .groupBy { it.parentKey }
            .forEach { (sourceKey, prefs) ->
                val group =
                    listOf(ProtoField(SP_SOURCE_KEY, ProtoWire.LEN, sourceKey.toByteArray(Charsets.UTF_8))) +
                        prefs.map { ProtoWire.messageField(SP_PREFS, it.payload) }
                out += ProtoWire.messageField(B_SOURCE_PREF, ProtoWire.encode(group))
            }
        live.filter { it.kind == SyncKind.EXT_STORE }.forEach { out += ProtoWire.messageField(B_EXT_STORE, it.payload) }
        live.filter { it.kind == SyncKind.SAVED_SEARCH }.forEach { out += ProtoWire.messageField(B_SAVED_SEARCH, it.payload) }
        live.firstOrNull { it.kind == SyncKind.EXTRA }?.let { out += ProtoWire.parse(it.payload) }

        return ProtoWire.encode(out)
    }

    // ------------------------------------------------------------------ comparing

    /** Same content apart from timestamps (and a category's uid): a tie that needs no write. */
    fun sameContent(
        kind: SyncKind,
        a: ByteArray,
        b: ByteArray,
    ): Boolean {
        if (a.contentEquals(b)) return true
        val ignored =
            when (kind) {
                SyncKind.MANGA -> intArrayOf(M_LAST_MODIFIED, M_FAVORITE_MODIFIED, M_HISTORY)
                SyncKind.CHAPTER -> intArrayOf(C_LAST_MODIFIED)
                SyncKind.CATEGORY -> intArrayOf(CAT_LAST_MODIFIED, CAT_UID)
                else -> return false
            }
        return try {
            ProtoWire
                .encode(ProtoWire.parse(a).without(*ignored))
                .contentEquals(ProtoWire.encode(ProtoWire.parse(b).without(*ignored)))
        } catch (_: ProtoWire.ProtoException) {
            false
        }
    }
}
