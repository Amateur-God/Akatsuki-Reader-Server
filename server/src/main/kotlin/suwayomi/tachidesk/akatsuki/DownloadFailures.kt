package suwayomi.tachidesk.akatsuki

import eu.kanade.tachiyomi.network.HttpException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Akatsuki: sorts download failures that retrying straight away can't fix, so the downloader backs
 * off a source instead of running through its whole queue (and flooding the log) in seconds.
 */
object DownloadFailures {
    /** After this many chapters of one source fail in a row, its remaining downloads are paused. */
    const val FAILED_CHAPTERS_LIMIT = 5

    /** After this many rate-limit waits in a row, its remaining downloads are paused. */
    const val RATE_LIMIT_STRIKES_LIMIT = 5

    private val rateLimitWaits = listOf(1.minutes, 2.minutes, 5.minutes, 10.minutes, 10.minutes)

    fun isRateLimited(e: Throwable): Boolean =
        causes(e).any { (it is HttpException && it.code == 429) || it.message?.contains("HTTP error 429") == true }

    /** Keiyoushi's captcha helper throws this when no one is there to solve the captcha. */
    fun needsInteraction(e: Throwable): Boolean = causes(e).any { it.message?.contains("Captcha needs interaction") == true }

    /** How long to wait after the [strike]th rate limit in a row (counted from 1). */
    fun rateLimitWait(strike: Int): Duration = rateLimitWaits[(strike - 1).coerceIn(0, rateLimitWaits.lastIndex)]

    /** One line for the log, without the stack trace. */
    fun summary(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "Unknown error"

    /**
     * A source's own failure (blocked, a Cloudflare check, a network or HTTP error), as opposed to a server fault:
     * logged as one line, since its stack trace only shows the source's request chain.
     */
    fun isSourceFailure(e: Throwable): Boolean = causes(e).any { it is java.io.IOException }

    private fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause.takeIf { cause -> cause !== it } }.take(10)
}
