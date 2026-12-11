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
}
