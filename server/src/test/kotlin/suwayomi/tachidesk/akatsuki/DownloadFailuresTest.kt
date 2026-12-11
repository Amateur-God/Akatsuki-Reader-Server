package suwayomi.tachidesk.akatsuki

import eu.kanade.tachiyomi.network.HttpException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class DownloadFailuresTest {
    @Test
    fun spotsRateLimitsAnywhereInTheCauseChain() {
        assertTrue(DownloadFailures.isRateLimited(HttpException(429)))
        assertTrue(DownloadFailures.isRateLimited(IOException("wrapped", HttpException(429))))
        assertTrue(DownloadFailures.isRateLimited(Exception("HTTP error 429")))
        assertFalse(DownloadFailures.isRateLimited(HttpException(500)))
        assertFalse(DownloadFailures.isRateLimited(IOException("timeout")))
    }

    @Test
    fun spotsCaptchasThatNeedSomeone() {
        val captcha = IllegalStateException("Captcha needs interaction, but the app isn't in the foreground")
        assertTrue(DownloadFailures.needsInteraction(captcha))
        assertTrue(DownloadFailures.needsInteraction(IOException("wrapped", captcha)))
        assertFalse(DownloadFailures.needsInteraction(HttpException(429)))
    }

    @Test
    fun waitsLongerAfterEachRateLimitUpToTenMinutes() {
        assertEquals(1.minutes, DownloadFailures.rateLimitWait(1))
        assertEquals(5.minutes, DownloadFailures.rateLimitWait(3))
        assertEquals(10.minutes, DownloadFailures.rateLimitWait(50))
    }

    @Test
    fun summarisesWithoutAStackTrace() {
        assertEquals("HTTP error 500", DownloadFailures.summary(HttpException(500)))
        assertEquals("IllegalStateException", DownloadFailures.summary(IllegalStateException()))
    }
}
