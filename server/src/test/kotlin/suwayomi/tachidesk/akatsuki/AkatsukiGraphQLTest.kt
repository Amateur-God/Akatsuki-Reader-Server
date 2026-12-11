package suwayomi.tachidesk.akatsuki

import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallengeRequiredException
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallenges
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The GraphQL additions the Akatsuki app relies on. */
class AkatsukiGraphQLTest : GraphQLTest() {
    @AfterEach
    fun tearDown() {
        clearTables(ChapterTable, MangaUserTable, MangaTable)
    }

    @Test
    fun capabilitiesIdentifyTheFork() {
        val response = graphql("{ akatsukiCapabilities { fork apiVersion features } }")
        response.assertNoErrors()
        assertEquals("akatsuki", response.dataPath("akatsukiCapabilities", "fork"))
        val features = response.dataPath("akatsukiCapabilities", "features") as List<*>
        assertTrue(features.isNotEmpty())
    }

    @Test
    fun ensureMangaCreatesOnceAndLooksUpAfterwards() {
        val mutation =
            """
            mutation(${'$'}input: AkatsukiEnsureMangaInput!) { akatsukiEnsureManga(input: ${'$'}input) }
            """.trimIndent()
        val input = mapOf("input" to mapOf("sourceId" to "123", "url" to "/manga/one", "title" to "One"))

        val first = graphql(mutation, input)
        first.assertNoErrors()
        val second = graphql(mutation, input)
        second.assertNoErrors()
        assertEquals(first.dataPath("akatsukiEnsureManga"), second.dataPath("akatsukiEnsureManga"))

        val lookup =
            graphql(
                """
                query(${'$'}s: LongString!, ${'$'}u: [String!]!) { akatsukiMangaIdsByUrl(sourceId: ${'$'}s, urls: ${'$'}u) { url mangaId } }
                """.trimIndent(),
                mapOf("s" to "123", "u" to listOf("/manga/one", "/manga/unknown")),
            )
        lookup.assertNoErrors()
        assertEquals(first.dataPath("akatsukiEnsureManga"), lookup.dataPath("akatsukiMangaIdsByUrl", "0", "mangaId"))
        assertNull(lookup.dataPath("akatsukiMangaIdsByUrl", "1", "mangaId"))
    }

    @Test
    fun inLibraryOnlyReportsLibraryManga() {
        val inLibrary = createLibraryManga("In library")
        val ensured =
            graphql(
                """
                mutation(${'$'}input: AkatsukiEnsureMangaInput!) { akatsukiEnsureManga(input: ${'$'}input) }
                """.trimIndent(),
                mapOf("input" to mapOf("sourceId" to "1", "url" to "/not-in-library", "title" to "Elsewhere")),
            ).dataPath("akatsukiEnsureManga").toString().toInt()

        assertEquals(setOf(inLibrary), LibraryAddDownloader.inLibrary(1, listOf(inLibrary, ensured)))
        assertEquals(emptySet(), LibraryAddDownloader.inLibrary(1, emptyList()))
    }

    @Test
    fun installExtensionsForSourcesTakesTheAppsVariables() {
        val mutation =
            """
            mutation(${'$'}ids: [LongString!]!) {
              akatsukiInstallExtensionsForSources(sourceIds: ${'$'}ids) { sourceId status extensionName }
            }
            """.trimIndent()
        val empty = graphql(mutation, mapOf("ids" to emptyList<String>()))
        empty.assertNoErrors()
        assertEquals(emptyList<Any>(), empty.dataPath("akatsukiInstallExtensionsForSources"))

        // The local source is always there, so no repository is asked.
        val local = graphql(mutation, mapOf("ids" to listOf("0")))
        local.assertNoErrors()
        assertEquals("0", local.dataPath("akatsukiInstallExtensionsForSources", "0", "sourceId"))
        assertEquals("AVAILABLE", local.dataPath("akatsukiInstallExtensionsForSources", "0", "status"))
    }

    @Test
    fun settingsCanBeToggled() {
        val update =
            """
            mutation(${'$'}v: Boolean!) {
              akatsukiUpdateSettings(patch: { downloadAllChaptersOnLibraryAdd: ${'$'}v }) { downloadAllChaptersOnLibraryAdd }
            }
            """.trimIndent()
        try {
            val off = graphql(update, mapOf("v" to false))
            off.assertNoErrors()
            assertEquals(false, off.dataPath("akatsukiUpdateSettings", "downloadAllChaptersOnLibraryAdd"))
            assertEquals(false, AkatsukiSettings.value.downloadAllChaptersOnLibraryAdd)
        } finally {
            graphql(update, mapOf("v" to true)).assertNoErrors()
        }
        assertEquals(true, AkatsukiSettings.value.downloadAllChaptersOnLibraryAdd)
    }

    @Test
    fun challengesAreTrackedUntilSolved() {
        val request =
            okhttp3.Request
                .Builder()
                .url("https://protected.example/page")
                .build()
        val exception = CloudflareChallenges.challengeRequired(request, null)
        assertTrue(exception is CloudflareChallengeRequiredException)
        assertTrue(exception.message!!.startsWith("AKATSUKI_CF_CHALLENGE"))

        val pending = graphql("{ akatsukiPendingChallenges { host url } }")
        pending.assertNoErrors()
        val hosts = (pending.dataPath("akatsukiPendingChallenges") as List<*>).map { it.path("host") }
        assertTrue("protected.example" in hosts)

        graphql("""mutation { akatsukiChallengeSolved(host: "protected.example") }""").assertNoErrors()
        val after = graphql("{ akatsukiPendingChallenges { host } }")
        assertNotNull(after.data)
        val hostsAfter = (after.dataPath("akatsukiPendingChallenges") as List<*>).map { it.path("host") }
        assertTrue("protected.example" !in hostsAfter)
    }
}
