package suwayomi.tachidesk.akatsuki.sync

/*
 * Akatsuki fork additions: SyncYomi's protocol v2 and the v1 compatibility on top of the item store.
 *
 * v2: a device uploads only what changed since its cursor, the server merges item by item and answers with what the
 * device is missing (other devices' changes since its cursor, and the stored items that won over its upload).
 * Every answer carries all live categories, as the app deletes local categories missing from it, and every manga in
 * an answer comes with all its chapters and history, as the app restores a manga as a whole.
 *
 * v1: the whole library as one backup, guarded by an ETag; an upload replaces the library.
 */

class SyncV2(
    private val store: SyncStore,
) {
    data class MergeAnswer(
        val backup: ByteArray,
        val cursor: Long,
        val changed: Boolean,
        val fullRequested: Boolean,
    )

    @Synchronized
    fun merge(
        device: String,
        upload: ByteArray,
        cursor: Long,
        full: Boolean,
        deletedCategoryUids: List<String> = emptyList(),
    ): MergeAnswer {
        val items = if (upload.isEmpty()) emptyList() else SyncItems.split(upload)
        val tombstones = deletedCategoryUids.map { SyncTombstone(SyncKind.CATEGORY, "uid:$it") }

        var since = cursor
        var fullRequested = false
        if (since < 0 || since > store.seq()) {
            // the device knows a store this one is not (a reset or another server): start over
            since = 0
            fullRequested = true
        }

        val res = SyncMerge.merge(store.lookupFor(items), items, tombstones)
        val seq = store.apply(res, device)

        if (full || since == 0L) {
            return MergeAnswer(SyncItems.render(store.all()), seq, changed = true, fullRequested = fullRequested)
        }

        val fromOthers = store.since(since).filter { it.seq > since && it.originDevice != device }
        val changed =
            res.changedForClient || fromOthers.isNotEmpty()
        val answer = LinkedHashMap<Pair<SyncKind, String>, SyncItem>()
        fromOthers.forEach { answer[it.kind to it.key] = it }
        res.returned.groupBy({ it.first }, { it.second }).forEach { (kind, keys) ->
            store.byKeys(kind, keys).forEach { answer[it.kind to it.key] = it }
        }
        store.categories().forEach { answer[it.kind to it.key] = it }
        completeFamilies(answer)
        return MergeAnswer(SyncItems.render(answer.values), seq, changed, fullRequested)
    }

    /** Every manga in the answer, or with a chapter or history entry in it, goes out whole. */
    private fun completeFamilies(answer: MutableMap<Pair<SyncKind, String>, SyncItem>) {
        val mangaKeys = HashSet<String>()
        for (it in answer.values) {
            when (it.kind) {
                SyncKind.MANGA -> mangaKeys += it.key
                SyncKind.CHAPTER, SyncKind.HISTORY -> mangaKeys += it.parentKey
                else -> Unit
            }
        }
        if (mangaKeys.isEmpty()) return
        val missing = mangaKeys.filter { (SyncKind.MANGA to it) !in answer }
        store.byKeys(SyncKind.MANGA, missing).forEach { answer[it.kind to it.key] = it }
        store.childrenOf(mangaKeys).forEach { answer.putIfAbsent(it.kind to it.key, it) }
    }

    /** Chapters (and other items) deleted on a device. Returns how many were deleted here. */
    @Synchronized
    fun delete(
        device: String,
        tombstones: List<SyncTombstone>,
    ): Int {
        val res = SyncMerge.merge(store.lookupFor(emptyList()), emptyList(), tombstones)
        store.apply(res, device)
        return res.tombstones.size
    }

    @Synchronized
    fun snapshot(): Pair<ByteArray, Long> = SyncItems.render(store.all()) to store.seq()

    // ------------------------------------------------------------------ v1

    fun etag(seq: Long) = "\"seq-$seq\""

    /** The whole library and its ETag, or null when nothing is stored. */
    @Synchronized
    fun v1Load(): Pair<ByteArray, String>? {
        if (store.isEmpty()) return null
        return SyncItems.render(store.all()) to etag(store.seq())
    }

    @Synchronized
    fun v1EtagMatches(ifMatch: String): Boolean {
        val seq = store.seq()
        if (ifMatch == etag(seq)) return true
        val legacy = store.legacy() ?: return false
        return legacy.first == ifMatch && legacy.second == seq
    }

    /**
     * Replaces the library with [backup] (a v1 device merged it with the library it downloaded), unless [ifMatch] is
     * stale. Returns the new ETag, or null on a conflict.
     */
    @Synchronized
    fun v1Store(
        device: String,
        backup: ByteArray,
        ifMatch: String?,
    ): String? {
        if (!ifMatch.isNullOrEmpty() && ifMatch != "*" && !store.isEmpty() && !v1EtagMatches(ifMatch)) return null
        return etag(replace(device, backup))
    }

    /** Makes the store hold exactly [backup]'s items. Returns the sequence afterwards. */
    @Synchronized
    fun replace(
        device: String,
        backup: ByteArray,
    ): Long {
        val items = SyncItems.split(backup)
        val res = SyncMergeResult()
        val uploaded = HashSet<Pair<SyncKind, String>>()
        val stored = store.all().associateBy { it.kind to it.key }
        for (it in items) {
            uploaded += it.kind to it.key
            val cur = stored[it.kind to it.key]
            if (cur == null || cur.deleted || !cur.payload.contentEquals(it.payload) || cur.refs != it.refs) res.writes += it
        }
        for (cur in stored.values) {
            if (!cur.deleted && (cur.kind to cur.key) !in uploaded) res.tombstones += SyncTombstone(cur.kind, cur.key)
        }
        return store.apply(res, device)
    }
}
