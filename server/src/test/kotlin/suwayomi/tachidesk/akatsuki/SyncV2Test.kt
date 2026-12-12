package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.akatsuki.sync.ProtoField
import suwayomi.tachidesk.akatsuki.sync.ProtoWire
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.long
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.longs
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.messages
import suwayomi.tachidesk.akatsuki.sync.ProtoWire.string
import suwayomi.tachidesk.akatsuki.sync.SyncHost
import suwayomi.tachidesk.akatsuki.sync.SyncItems
import suwayomi.tachidesk.akatsuki.sync.SyncKind
import suwayomi.tachidesk.akatsuki.sync.SyncStore
import suwayomi.tachidesk.akatsuki.sync.SyncV2
import java.io.File
import java.nio.file.Files

class SyncV2Test {
    private val dir: File = Files.createTempDirectory("akatsuki-sync-test").toFile()
    private val store = SyncStore(dir)
    private val sync = SyncV2(store)

    @AfterEach
    fun cleanUp() {
        store.close()
        dir.deleteRecursively()
    }

    // ------------------------------------------------------------------ backup builders (the app's field numbers)

    private fun str(
        n: Int,
        s: String,
    ) = ProtoField(n, ProtoWire.LEN, s.toByteArray())

    private fun num(
        n: Int,
        v: Long,
    ) = ProtoWire.varintField(n, v)

    private fun msg(
        n: Int,
        fields: List<ProtoField>,
    ) = ProtoWire.messageField(n, ProtoWire.encode(fields))

    private fun chapter(
        url: String,
        order: Long,
        read: Boolean = false,
        version: Long = 1,
        modified: Long = 1000,
    ) = msg(
        16,
        listOfNotNull(
            str(1, url),
            str(2, "Chapter $url"),
            if (read) num(4, 1) else null,
            num(10, order),
            num(11, modified),
            num(12, version),
        ),
    )

    private fun manga(
        url: String,
        chapters: List<ProtoField> = emptyList(),
        categoryOrders: List<Long> = emptyList(),
        version: Long = 1,
        modified: Long = 1000,
        history: List<ProtoField> = emptyList(),
    ) = msg(
        1,
        listOf(num(1, 42), str(2, url), str(3, "Title $url")) +
            chapters + categoryOrders.map { num(17, it) } + history +
            listOf(num(106, modified), num(109, version), ProtoField(999, ProtoWire.LEN, "unknown".toByteArray())),
    )

    private fun category(
        name: String,
        order: Long,
        uid: Long,
        version: Long = 1,
    ) = msg(2, listOf(str(1, name), num(2, order), num(601, version), num(602, uid), num(603, 1000)))

    private fun backup(vararg fields: ProtoField) = ProtoWire.encode(fields.toList())

    private fun parsed(bytes: ByteArray) = ProtoWire.parse(bytes)

    private fun mangaUrls(bytes: ByteArray) = parsed(bytes).messages(1).map { parsed(it).string(2) }.toSet()

    private fun categoryNames(bytes: ByteArray) = parsed(bytes).messages(2).map { parsed(it).string(1) }.toSet()

    private fun chapterUrls(
        bytes: ByteArray,
        mangaUrl: String,
    ) = parsed(bytes)
        .messages(1)
        .map { parsed(it) }
        .first { it.string(2) == mangaUrl }
        .messages(16)
        .map { parsed(it).string(1) }

    // ------------------------------------------------------------------ tests

    @Test
    fun splitAndRenderKeepEveryField() {
        val original =
            backup(
                category("Reading", 0, 11),
                manga(
                    "/a",
                    listOf(chapter("/a/1", 0), chapter("/a/2", 1, read = true)),
                    listOf(0),
                    history = listOf(msg(104, listOf(str(1, "/a/1"), num(2, 1_700_000_000_000)))),
                ),
                msg(101, listOf(str(1, "Source"), num(2, 42))),
                msg(104, listOf(str(1, "pref"), str(2, "value"))),
                ProtoField(610, ProtoWire.LEN, "feed".toByteArray()),
            )
        val rendered = SyncItems.render(SyncItems.split(original))
        val m = parsed(parsed(rendered).messages(1).single())
        assertEquals(listOf("/a/1", "/a/2"), m.messages(16).map { parsed(it).string(1) })
        assertEquals(1, m.messages(104).size)
        assertEquals(listOf(0L), m.longs(17))
        assertEquals("unknown", m.first { it.number == 999 }.string())
        assertEquals("feed", parsed(rendered).first { it.number == 610 }.string())
        assertEquals(42L, parsed(parsed(rendered).messages(101).single()).long(2))
        // rendering what was rendered changes nothing
        assertArrayEquals(rendered, SyncItems.render(SyncItems.split(rendered)))
    }

    @Test
    fun twoDevicesSeeEachOthersChanges() {
        val first = sync.merge("A", backup(category("Reading", 0, 11), manga("/a", listOf(chapter("/a/1", 0)), listOf(0))), 0, full = true)
        assertTrue(first.changed)
        assertTrue(first.cursor > 0)

        // B joins with a manga of its own
        val b = sync.merge("B", backup(manga("/b", listOf(chapter("/b/1", 0)))), 0, full = true)
        assertEquals(setOf("/a", "/b"), mangaUrls(b.backup))
        assertEquals(setOf("Reading"), categoryNames(b.backup))

        // A reads a chapter: only that chapter goes up, A gets B's manga back
        val a2 =
            sync.merge(
                "A",
                backup(manga("/a", listOf(chapter("/a/1", 0, read = true, version = 2)), listOf(0))),
                first.cursor,
                full = false,
            )
        assertTrue(a2.changed)
        assertEquals(setOf("/b"), mangaUrls(a2.backup))
        assertEquals(setOf("Reading"), categoryNames(a2.backup))

        // B gets A's manga whole, with every chapter and its category
        val b2 = sync.merge("B", ByteArray(0), b.cursor, full = false)
        assertTrue(b2.changed)
        assertEquals(setOf("/a"), mangaUrls(b2.backup))
        val ch = parsed(parsed(parsed(b2.backup).messages(1).single()).messages(16).single())
        assertEquals(1L, ch.long(4))
        assertEquals(listOf(0L), parsed(parsed(b2.backup).messages(1).single()).longs(17))

        // nothing new: unchanged, yet the categories are still there
        val b3 = sync.merge("B", ByteArray(0), b2.cursor, full = false)
        assertFalse(b3.changed)
        assertEquals(emptySet<String>(), mangaUrls(b3.backup))
        assertEquals(setOf("Reading"), categoryNames(b3.backup))
    }

    @Test
    fun olderUploadLosesAndTheStoredItemComesBack() {
        val a = sync.merge("A", backup(manga("/a", listOf(chapter("/a/1", 0, read = true, version = 3)))), 0, full = true)
        val b = sync.merge("B", backup(manga("/a", listOf(chapter("/a/1", 0, read = false, version = 1)))), a.cursor, full = false)
        assertTrue(b.changed)
        val ch = parsed(parsed(parsed(b.backup).messages(1).single()).messages(16).single())
        assertEquals(1L, ch.long(4))
        assertEquals(3L, ch.long(12))
    }

    @Test
    fun deletedCategoriesAndChaptersLeaveTheLibrary() {
        val a =
            sync.merge(
                "A",
                backup(category("Reading", 0, 11), category("Done", 1, 12), manga("/a", listOf(chapter("/a/1", 0), chapter("/a/2", 1)))),
                0,
                full = true,
            )
        val chapterKey = SyncItems.chapterKey(SyncItems.mangaKey(42, "/a"), "/a/2")
        val tombstones = SyncHost.parseDeletions("""{"deletedChapters":["${chapterKey.replace("\u001f", "\\u001f")}"]}""")
        assertEquals(1, sync.delete("A", tombstones))
        assertEquals(0, sync.delete("A", tombstones))

        val a2 = sync.merge("A", ByteArray(0), a.cursor, full = false, deletedCategoryUids = listOf("12"))
        assertEquals(setOf("Reading"), categoryNames(a2.backup))

        val full = sync.snapshot().first
        assertEquals(setOf("Reading"), categoryNames(full))
        assertEquals(listOf("/a/1"), chapterUrls(full, "/a"))
    }

    private fun categoryWithId(
        name: String,
        order: Long,
        uid: Long,
        id: Long,
        parent: Long = 0,
    ) = msg(
        2,
        listOfNotNull(
            str(1, name),
            num(2, order),
            num(3, id),
            num(601, 1),
            num(602, uid),
            if (parent !=
                0L
            ) {
                num(901, parent)
            } else {
                null
            },
        ),
    )

    private fun mangaInIds(
        url: String,
        vararg ids: Long,
    ) = msg(1, listOf(num(1, 42), str(2, url), str(3, "T $url"), num(109, 1)) + ids.map { num(613, it) })

    @Test
    fun categoryIdsAgreeAcrossDevices() {
        // both devices number their own categories from id 1 and order 0
        val a = sync.merge("A", backup(categoryWithId("Reading", 0, 11, 1), mangaInIds("/a", 1)), 0, full = true)
        sync.merge(
            "B",
            backup(categoryWithId("Favs", 0, 21, 1), categoryWithId("Sub", 0, 22, 2, parent = 1), mangaInIds("/b", 1), mangaInIds("/s", 2)),
            0,
            full = true,
        )
        val answer = sync.merge("A", ByteArray(0), a.cursor, full = true).backup
        val cats = parsed(answer).messages(2).map { parsed(it) }.associateBy { it.string(1) }
        assertEquals(
            3,
            cats.values
                .map { it.long(3) }
                .toSet()
                .size,
        )
        assertEquals(setOf(0L, 1L), setOf(cats.getValue("Reading").long(2), cats.getValue("Favs").long(2)))
        assertEquals(cats.getValue("Favs").long(3), cats.getValue("Sub").long(901))
        assertEquals(0L, cats.getValue("Reading").long(901))

        fun categoryOf(url: String) =
            parsed(answer)
                .messages(1)
                .map { parsed(it) }
                .first { it.string(2) == url }
                .longs(613)
                .single()
        assertEquals(cats.getValue("Reading").long(3), categoryOf("/a"))
        assertEquals(cats.getValue("Favs").long(3), categoryOf("/b"))
        assertEquals(cats.getValue("Sub").long(3), categoryOf("/s"))
        // a device sending the answer back changes no category or manga (only the source entry render added is new)
        val seq = store.seq()
        sync.merge("A", answer, store.seq(), full = true)
        assertTrue(store.all().filter { it.kind == SyncKind.CATEGORY || it.kind == SyncKind.MANGA }.all { it.seq <= seq })
    }

    @Test
    fun aCursorFromAnotherStoreAsksForAFullSync() {
        sync.merge("A", backup(manga("/a")), 0, full = true)
        val b = sync.merge("B", ByteArray(0), 999, full = false)
        assertTrue(b.fullRequested)
        assertEquals(setOf("/a"), mangaUrls(b.backup))
    }

    @Test
    fun v1UploadsReplaceTheLibraryAndStaleOnesConflict() {
        assertNull(sync.v1Load())
        val etag = sync.v1Store("A", backup(manga("/a"), manga("/b")), null)
        assertNotNull(etag)
        assertEquals(etag, sync.v1Load()!!.second)
        val etag2 = sync.v1Store("A", backup(manga("/b")), etag)
        assertNotNull(etag2)
        assertEquals(setOf("/b"), mangaUrls(sync.v1Load()!!.first))
        assertNull(sync.v1Store("B", backup(manga("/c")), etag))
        // the same library again is no change
        assertEquals(etag2, sync.v1Store("A", backup(manga("/b")), etag2))
    }

    @Test
    fun storeSurvivesAReopen() {
        val a = sync.merge("A", backup(manga("/a", listOf(chapter("/a/1", 0)))), 0, full = true)
        store.close()
        SyncStore(dir).use { reopened ->
            assertEquals(a.cursor, reopened.seq())
            assertEquals(1, reopened.all().count { it.kind == SyncKind.CHAPTER })
        }
        // reopen for cleanUp
        SyncStore(dir).close()
    }
}
