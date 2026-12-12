package suwayomi.tachidesk.akatsuki.sync

/*
 * Akatsuki fork additions: merging uploaded sync items into the stored ones, after SyncYomi's internal/merge.
 *
 * An uploaded item replaces the stored one when its version is higher, or, at the same version, when it is newer and
 * differs. When the stored item wins, it goes back to the device ("returned"). A deleted item stays deleted unless the
 * upload is newer than the deletion. Sections (preferences, sources and so on) are replaced when they differ.
 */

data class SyncTombstone(
    val kind: SyncKind,
    val key: String,
    /** When the item was deleted (seconds); 0 for "now". */
    val at: Long = 0,
)

interface SyncLookup {
    fun get(
        kind: SyncKind,
        key: String,
    ): SyncItem?

    fun liveCategoryByName(name: String): SyncItem?
}

class SyncMergeResult {
    val writes = ArrayList<SyncItem>()
    val tombstones = ArrayList<SyncTombstone>()
    val returned = ArrayList<Pair<SyncKind, String>>()
    var changedForClient = false
}

object SyncMerge {
    fun merge(
        store: SyncLookup,
        items: List<SyncItem>,
        tombstones: List<SyncTombstone>,
    ): SyncMergeResult {
        val res = SyncMergeResult()
        val emitted = HashSet<Pair<SyncKind, String>>()
        val categoryRemap = HashMap<String, String>()

        for (tb in tombstones) {
            var key = tb.key
            if (tb.kind == SyncKind.CATEGORY && store.get(tb.kind, key) == null && key.startsWith("name:")) {
                store.liveCategoryByName(key.removePrefix("name:"))?.let { key = it.key }
            }
            if (!emitted.add(tb.kind to key)) continue
            val cur = store.get(tb.kind, key)
            if (cur != null && !cur.deleted) res.tombstones += SyncTombstone(tb.kind, key, SyncItems.normalizeTimestamp(tb.at))
        }

        // categories first, so manga can follow a category the store knows under another key
        for (it in items.filter { it.kind == SyncKind.CATEGORY }) {
            var cur = store.get(SyncKind.CATEGORY, it.key)
            if (cur == null && it.name.isNotEmpty()) {
                store.liveCategoryByName(it.name)?.let { byName ->
                    cur = byName
                    categoryRemap[it.key] = byName.key
                    it.key = byName.key
                }
            }
            byVersion(res, it, cur)
        }

        for (it in items) {
            when {
                it.kind == SyncKind.CATEGORY -> {
                    Unit
                }

                it.kind == SyncKind.MANGA || it.kind == SyncKind.CHAPTER || it.kind == SyncKind.HISTORY -> {
                    if (it.kind == SyncKind.MANGA && categoryRemap.isNotEmpty()) {
                        it.refs.replaceAll { ref -> categoryRemap[ref] ?: ref }
                    }
                    versioned(res, it, store.get(it.kind, it.key))
                }

                it.kind.isSection -> {
                    val cur = store.get(it.kind, it.key)
                    if (cur == null || cur.deleted || !cur.payload.contentEquals(it.payload)) res.writes += it
                }
            }
        }
        return res
    }

    private fun byVersion(
        res: SyncMergeResult,
        it: SyncItem,
        cur: SyncItem?,
    ) {
        when {
            cur == null -> res.writes += it
            cur.deleted -> if (it.version > cur.version) res.writes += it else returnItem(res, cur)
            it.version > cur.version -> res.writes += it
            it.version < cur.version -> returnItem(res, cur)
            else -> tiebreak(res, it, cur)
        }
    }

    private fun versioned(
        res: SyncMergeResult,
        it: SyncItem,
        cur: SyncItem?,
    ) {
        val modified = SyncItems.normalizeTimestamp(it.modifiedAt)
        when {
            cur == null -> {
                res.writes += it
            }

            cur.deleted -> {
                if (it.version > cur.version || modified > SyncItems.normalizeTimestamp(cur.modifiedAt)) {
                    res.writes += it
                } else {
                    returnItem(res, cur)
                }
            }

            it.version > cur.version -> {
                res.writes += it
            }

            it.version < cur.version -> {
                returnItem(res, cur)
            }

            else -> {
                tiebreak(res, it, cur)
            }
        }
    }

    private fun tiebreak(
        res: SyncMergeResult,
        it: SyncItem,
        cur: SyncItem,
    ) {
        if (SyncItems.sameContent(it.kind, it.payload, cur.payload) && it.refs == cur.refs) return
        val mine = SyncItems.normalizeTimestamp(it.modifiedAt)
        val theirs = SyncItems.normalizeTimestamp(cur.modifiedAt)
        when {
            mine > theirs -> res.writes += it
            mine < theirs -> returnItem(res, cur)
        }
    }

    private fun returnItem(
        res: SyncMergeResult,
        cur: SyncItem,
    ) {
        res.returned += cur.kind to cur.key
        res.changedForClient = true
    }
}
