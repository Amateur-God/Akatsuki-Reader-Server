package suwayomi.tachidesk.akatsuki.vpn

/*
 * Akatsuki fork additions: the server's own traffic (its update checks and WebUI downloads from GitHub) goes out
 * directly instead of through the VPN or SOCKS proxy meant for sources.
 *
 * VPN exits are shared by many people, so GitHub's API, which allows 60 requests an hour per address without a
 * login, has usually used them up and refuses the server's checks. A server without a direct route (one that can
 * only reach the internet through its proxy) still works: the request is retried through the regular client.
 */

import eu.kanade.tachiyomi.network.NetworkHelper
import io.github.oshai.kotlinlogging.KotlinLogging
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy
import kotlin.coroutines.cancellation.CancellationException

object DirectFirst {
    private val logger = KotlinLogging.logger {}
    private val network: NetworkHelper by injectLazy()

    /** Runs [block] with a client that ignores the proxy settings and, if it fails, with the regular client. */
    suspend fun <T> request(block: suspend (OkHttpClient) -> T): T =
        try {
            block(WireproxyBinary.directClient)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug(e) { "Direct request failed, retrying through the regular client" }
            block(network.client)
        }
}
