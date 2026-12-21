@file:Suppress("unused")

package suwayomi.tachidesk.graphql.akatsuki

/*
 * Akatsuki fork additions: GraphQL API used by the Akatsuki Reader app.
 * Lives under suwayomi.tachidesk.graphql because the schema generator only scans that package.
 */

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.akatsuki.AkatsukiSettings
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallenges
import suwayomi.tachidesk.akatsuki.cloudflare.PendingCloudflareChallenge
import suwayomi.tachidesk.akatsuki.flaresolverr.FlareSolverrManager
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.directives.RequirePermissions
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.server.generated.BuildConfig
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.user.UserPermission

/** Version of the Akatsuki API. Bump it when the app needs to know about a change. */
const val AKATSUKI_API_VERSION = 1

/** A series moved from one source to another (see MigrationLog). */
data class AkatsukiMigration(
    val seq: Long,
    val fromSourceId: Long,
    val fromUrl: String,
    val toSourceId: Long,
    val toUrl: String,
) {
    constructor(entry: suwayomi.tachidesk.akatsuki.MigrationLog.Entry) :
        this(entry.seq, entry.fromSourceId, entry.fromUrl, entry.toSourceId, entry.toUrl)
}

data class AkatsukiCapabilities(
    val fork: String,
    val apiVersion: Int,
    val serverVersion: String,
    val features: List<String>,
)

data class AkatsukiSettingsType(
    val downloadAllChaptersOnLibraryAdd: Boolean,
    val flareSolverrManaged: Boolean,
    val flareSolverrAutoUpdate: Boolean,
    val flareSolverrPort: Int,
    val flareSolverrShared: Boolean,
    val vpnEnabled: Boolean,
    val vpnAutoSwitch: Boolean,
    val vpnFailClosed: Boolean,
    val vpnPort: Int,
)

data class AkatsukiVpnServer(
    val name: String,
    /** host:port of the VPN server. */
    val endpoint: String,
    /** Did not answer in the last few minutes. */
    val failing: Boolean,
    /** Sites that blocked or rate-limited the server on this VPN server lately. */
    val refusedBy: List<String>,
)

data class AkatsukiVpnSwitch(
    val at: Long,
    val from: String?,
    val to: String,
    val reason: String,
)

data class AkatsukiVpnStatus(
    val enabled: Boolean,
    val status: String,
    val current: String?,
    val exitIp: String?,
    /** The server's browser started before the VPN took over; restart the server so it uses the VPN too. */
    val restartNeeded: Boolean,
    val servers: List<AkatsukiVpnServer>,
    val lastSwitch: AkatsukiVpnSwitch?,
    val wireproxyVersion: String,
    /** False on a platform wireproxy has no build for. */
    val supported: Boolean,
)

fun currentVpnStatus(): AkatsukiVpnStatus {
    val vpn = suwayomi.tachidesk.akatsuki.vpn.VpnManager
    return AkatsukiVpnStatus(
        enabled = AkatsukiSettings.value.vpnEnabled,
        status = vpn.status,
        current = vpn.current,
        exitIp = vpn.exitIp,
        restartNeeded = vpn.restartNeeded,
        servers = vpn.serverStatuses().map { AkatsukiVpnServer(it.name, it.endpoint, it.failing, it.refusedBy) },
        lastSwitch = vpn.lastSwitch?.let { AkatsukiVpnSwitch(it.at, it.from, it.to, it.reason) },
        wireproxyVersion = suwayomi.tachidesk.akatsuki.vpn.WireproxyBinary.VERSION,
        supported = suwayomi.tachidesk.akatsuki.vpn.WireproxyBinary.asset != null,
    )
}

data class AkatsukiFlareSolverrStatus(
    val managed: Boolean,
    val status: String,
    val version: String?,
    val enabled: Boolean,
    val url: String,
)

data class AkatsukiCloudflareChallenge(
    val host: String,
    val url: String,
    val since: Long,
    val lastSeen: Long,
    val failures: Int,
)

data class AkatsukiMangaUrlMatch(
    val url: String,
    val mangaId: Int?,
)

fun PendingCloudflareChallenge.toType() = AkatsukiCloudflareChallenge(host, url, since, lastSeen, failures)

fun currentAkatsukiSettings(): AkatsukiSettingsType =
    AkatsukiSettings.value.let {
        AkatsukiSettingsType(
            downloadAllChaptersOnLibraryAdd = it.downloadAllChaptersOnLibraryAdd,
            flareSolverrManaged = it.flareSolverrManaged,
            flareSolverrAutoUpdate = it.flareSolverrAutoUpdate,
            flareSolverrPort = it.flareSolverrPort,
            flareSolverrShared = it.flareSolverrShared,
            vpnEnabled = it.vpnEnabled,
            vpnAutoSwitch = it.vpnAutoSwitch,
            vpnFailClosed = it.vpnFailClosed,
            vpnPort = it.vpnPort,
        )
    }

data class AkatsukiServerUpdate(
    val canUpdate: Boolean,
    val reason: String?,
    val requested: Boolean,
)

fun suwayomi.tachidesk.akatsuki.ServerSelfUpdate.State.toType() = AkatsukiServerUpdate(canUpdate, reason, requested)

data class AkatsukiSyncHost(
    /** Path of the SyncYomi API on this server, relative to the server address. */
    val path: String,
    val apiKey: String,
)

data class AkatsukiLoad(
    val backgroundInFlight: Int,
    val backgroundLimit: Int,
    val interactiveInFlight: Int,
    /** What the server found short at its last check (empty while it keeps up); the limit follows it. */
    val pressure: List<String>,
)

class AkatsukiQuery {
    /** Whether the WebUI can update this server, and why not. */
    @RequireAuth
    fun akatsukiServerUpdate(): AkatsukiServerUpdate =
        suwayomi.tachidesk.akatsuki.ServerSelfUpdate
            .state()
            .toType()

    /** The SyncYomi API key for the app's SyncYomi sync with this server. */
    @RequireAuth
    fun akatsukiSyncHost(): AkatsukiSyncHost =
        AkatsukiSyncHost(
            path = "/api/sync",
            apiKey =
                suwayomi.tachidesk.akatsuki.sync.SyncHost
                    .apiKey(),
        )

    /** Lets clients detect an Akatsuki server. Needs no login so the app can probe before asking for credentials. */
    fun akatsukiCapabilities(): AkatsukiCapabilities =
        AkatsukiCapabilities(
            fork = "akatsuki",
            apiVersion = AKATSUKI_API_VERSION,
            serverVersion = BuildConfig.AKATSUKI_RELEASE,
            features =
                listOf(
                    "download-all-on-library-add",
                    "managed-flaresolverr",
                    "cloudflare-challenges",
                    "manga-by-url",
                    "sync-host",
                    "sync-v2",
                    "cloudflare-bypass-status",
                    "vpn",
                    "server-update",
                    "request-lanes",
                    "migration-log",
                ),
        )

    @RequireAuth
    fun akatsukiSettings(): AkatsukiSettingsType = currentAkatsukiSettings()

    /** Library migrations recorded after [after] (a seq from an earlier answer), oldest first; all of them for null. */
    @RequireAuth
    fun akatsukiMigrations(after: Long? = null): List<AkatsukiMigration> =
        suwayomi.tachidesk.akatsuki.MigrationLog
            .since(after)
            .map(::AkatsukiMigration)

    @RequireAuth
    fun akatsukiFlareSolverrStatus(): AkatsukiFlareSolverrStatus =
        AkatsukiFlareSolverrStatus(
            managed = AkatsukiSettings.value.flareSolverrManaged,
            status = FlareSolverrManager.status,
            version = FlareSolverrManager.runningVersion,
            enabled = serverConfig.flareSolverrEnabled.value,
            url = serverConfig.flareSolverrUrl.value,
        )

    /** Hosts where a human has to solve a Cloudflare challenge in the server's browser. */
    @RequireAuth
    fun akatsukiPendingChallenges(): List<AkatsukiCloudflareChallenge> =
        CloudflareChallenges.pending.value.values
            .sortedBy { it.since }
            .map { it.toType() }

    /** The VPN: whether it is on, the server in use, the exit IP and the servers set up (never their keys). */
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiVpn(): AkatsukiVpnStatus = currentVpnStatus()

    /** How busy the server is with the app's background requests and the user's requests to sources. */
    @RequireAuth
    fun akatsukiLoad(): AkatsukiLoad =
        AkatsukiLoad(
            backgroundInFlight =
                suwayomi.tachidesk.akatsuki.RequestAdmission
                    .backgroundInFlight(),
            backgroundLimit =
                suwayomi.tachidesk.akatsuki.RequestAdmission
                    .currentLimit(),
            interactiveInFlight =
                suwayomi.tachidesk.akatsuki.RequestAdmission
                    .interactiveInFlight(),
            pressure = suwayomi.tachidesk.akatsuki.ServerLoad.pressure,
        )

    /** Hosts the server is getting past Cloudflare for right now (with FlareSolverr). */
    @RequireAuth
    fun akatsukiCloudflareBypasses(): List<String> = CloudflareChallenges.activeBypasses()

    /**
     * True when the server holds a Cloudflare clearance cookie for [url]'s host.
     * A positive answer also clears the host from the pending list and retries failed downloads.
     */
    @RequireAuth
    fun akatsukiCloudflareSolved(url: String): Boolean {
        val solved = CloudflareChallenges.hasClearance(url)
        if (solved) {
            url.toHttpUrlOrNull()?.host?.let { CloudflareChallenges.markSolved(it) }
        }
        return solved
    }

    /** Maps source urls to server manga ids, without creating anything. Unknown urls give a null id. */
    @RequireAuth
    fun akatsukiMangaIdsByUrl(
        sourceId: Long,
        urls: List<String>,
    ): List<AkatsukiMangaUrlMatch> {
        if (urls.isEmpty()) return emptyList()
        val found =
            transaction {
                MangaTable
                    .select(MangaTable.id, MangaTable.url)
                    .where { (MangaTable.sourceReference eq sourceId) and (MangaTable.url inList urls) }
                    .associate { it[MangaTable.url] to it[MangaTable.id].value }
            }
        return urls.map { AkatsukiMangaUrlMatch(it, found[it]) }
    }
}
