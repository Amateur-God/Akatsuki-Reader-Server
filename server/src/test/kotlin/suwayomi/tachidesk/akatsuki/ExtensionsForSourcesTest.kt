package suwayomi.tachidesk.akatsuki

import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.manga.model.dataclass.ExtensionInfo
import suwayomi.tachidesk.manga.model.dataclass.ExtensionSource
import kotlin.test.Test
import kotlin.test.assertEquals

class ExtensionsForSourcesTest {
    private fun extension(
        pkg: String,
        version: Long,
        vararg ids: Long,
    ) = ExtensionInfo(
        storeIndexUrl = "https://example.invalid/repo.json",
        name = pkg,
        pkgName = pkg,
        apkUrl = "$pkg.apk",
        jarUrl = null,
        iconUrl = "",
        extensionLib = "1.4",
        versionCode = version,
        versionName = "1.4.$version",
        lang = "en",
        contentWarning = ContentWarning.SAFE,
        sources = ids.map { ExtensionSource(it, "s$it", "en", "", null, ContentWarning.SAFE) },
    )

    @Test
    fun mapsEachSourceToTheExtensionThatProvidesIt() {
        val a = extension("a", 1, 10, 11)
        val b = extension("b", 1, 20)
        val result = ExtensionsForSources.providers(listOf(10, 20, 99), listOf(a, b))
        assertEquals(mapOf(10L to a, 20L to b), result)
    }

    @Test
    fun prefersTheNewestVersionWhenRepositoriesOverlap() {
        val old = extension("a", 1, 10)
        val new = extension("a", 5, 10)
        assertEquals(new, ExtensionsForSources.providers(listOf(10), listOf(old, new))[10])
    }
}
