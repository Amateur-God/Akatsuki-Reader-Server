package suwayomi.tachidesk.akatsuki

import okhttp3.Request
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallengeRequiredException
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallenges
import java.io.IOException
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudflareChallengesTest {
    private val host = "challenge-test.example"

    @AfterTest
    fun cleanUp() = CloudflareChallenges.dismiss(host)

    @Test
    fun bypassesAreListedWhileTheyRun() {
        val seen =
            CloudflareChallenges.bypassing("bypass.example") {
                CloudflareChallenges.bypassing("bypass.example") { CloudflareChallenges.activeBypasses() } +
                    CloudflareChallenges.activeBypasses()
            }
        assertEquals(listOf("bypass.example", "bypass.example"), seen)
        assertFalse("bypass.example" in CloudflareChallenges.activeBypasses())
        runCatching { CloudflareChallenges.bypassing("bypass.example") { error("FlareSolverr failed") } }
        assertTrue(CloudflareChallenges.activeBypasses().isEmpty())
    }

    @Test
    fun findsTheChallengeInsideAnExtensionsWrapper() {
        val challenge = CloudflareChallengeRequiredException("https://$host/", host)
        val wrapped = IOException("AKATSUKI_CF_CHALLENGE url=https://$host/", challenge)
        assertEquals(challenge, CloudflareChallenges.challengeIn(wrapped))
        assertNull(CloudflareChallenges.challengeIn(IOException("HTTP error 400")))
    }

    @Test
    fun skipsTheSolverOnlyWithinTheBackOff() {
        assertFalse(CloudflareChallenges.recentlyNeedsHuman(host))
        CloudflareChallenges.challengeRequired(Request.Builder().url("https://$host/manga/1").build(), null)
        val now = Instant.now().epochSecond
        assertTrue(CloudflareChallenges.recentlyNeedsHuman(host, now))
        assertFalse(CloudflareChallenges.recentlyNeedsHuman(host, now + 11 * 60))
        CloudflareChallenges.dismiss(host)
        assertFalse(CloudflareChallenges.recentlyNeedsHuman(host, now))
    }

    @Test
    fun tellsABlockPageFromAChallenge() {
        val block =
            """<title>Attention Required! | Cloudflare</title><div id="cf-error-details">""" +
                """<h1 data-translate="block_headline">Sorry, you have been blocked</h1>"""
        val challenge =
            """<title>Just a moment...</title><script src="/cdn-cgi/challenge-platform/h/b/orchestrate"></script>"""
        assertTrue(CloudflareChallenges.isBlockPage(block))
        assertFalse(CloudflareChallenges.isBlockPage(challenge))
        assertFalse(CloudflareChallenges.isBlockPage("<html>ok</html>"))
    }

    @Test
    fun aBlockSkipsTheHostForAnHourAndIsNotAChallenge() {
        val blocked = CloudflareChallenges.blocked(host)
        val now = Instant.now().epochSecond
        assertTrue(CloudflareChallenges.isBlocked(host, now))
        assertFalse(CloudflareChallenges.isBlocked(host, now + 61 * 60))
        assertFalse(host in CloudflareChallenges.pending.value)
        assertEquals(blocked, CloudflareChallenges.blockedIn(IOException("wrapped", blocked)))
        assertNull(CloudflareChallenges.challengeIn(blocked))
        assertFalse(blocked.message!!.contains("AKATSUKI_CF_CHALLENGE"))
        CloudflareChallenges.passed(host)
        assertFalse(CloudflareChallenges.isBlocked(host, now))
    }
}
