@file:Suppress("unused")

package suwayomi.tachidesk.graphql.akatsuki

/*
 * Akatsuki fork additions: GraphQL mutations used by the Akatsuki Reader app.
 */

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.akatsuki.AkatsukiSettings
import suwayomi.tachidesk.akatsuki.ExtensionsForSources
import suwayomi.tachidesk.akatsuki.cloudflare.CloudflareChallenges
import suwayomi.tachidesk.akatsuki.flaresolverr.FlareSolverrManager
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.directives.RequirePermissions
import suwayomi.tachidesk.manga.impl.MangaList.insertOrUpdate
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.UserPermission
import java.util.concurrent.CompletableFuture

class AkatsukiMutation {
    data class AkatsukiSettingsPatch(
        val downloadAllChaptersOnLibraryAdd: Boolean? = null,
        val flareSolverrManaged: Boolean? = null,
        val flareSolverrAutoUpdate: Boolean? = null,
        val flareSolverrPort: Int? = null,
        val flareSolverrShared: Boolean? = null,
        val vpnEnabled: Boolean? = null,
        val vpnAutoSwitch: Boolean? = null,
        val vpnFailClosed: Boolean? = null,
        val vpnPort: Int? = null,
    )

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiUpdateSettings(patch: AkatsukiSettingsPatch): AkatsukiSettingsType {
        val before = AkatsukiSettings.value
        val after =
            AkatsukiSettings.update { current ->
                current.copy(
                    downloadAllChaptersOnLibraryAdd = patch.downloadAllChaptersOnLibraryAdd ?: current.downloadAllChaptersOnLibraryAdd,
                    flareSolverrManaged = patch.flareSolverrManaged ?: current.flareSolverrManaged,
                    flareSolverrAutoUpdate = patch.flareSolverrAutoUpdate ?: current.flareSolverrAutoUpdate,
                    flareSolverrPort = patch.flareSolverrPort?.takeIf { it in 1..65535 } ?: current.flareSolverrPort,
                    flareSolverrShared = patch.flareSolverrShared ?: current.flareSolverrShared,
                    vpnEnabled = patch.vpnEnabled ?: current.vpnEnabled,
                    vpnAutoSwitch = patch.vpnAutoSwitch ?: current.vpnAutoSwitch,
                    vpnFailClosed = patch.vpnFailClosed ?: current.vpnFailClosed,
                    vpnPort = patch.vpnPort?.takeIf { it in 1024..65535 } ?: current.vpnPort,
                )
            }
        if (before.flareSolverrManaged != after.flareSolverrManaged ||
            before.flareSolverrPort != after.flareSolverrPort ||
            before.flareSolverrShared != after.flareSolverrShared
        ) {
            // a running FlareSolverr keeps its port and address, so stop it before starting again
            FlareSolverrManager.stop()
            if (after.flareSolverrManaged) FlareSolverrManager.start()
        }
        suwayomi.tachidesk.akatsuki.vpn.VpnManager
            .settingsChanged(before, after)
        return currentAkatsukiSettings()
    }

    /**
     * Adds a VPN server from a WireGuard (wg-quick) config, or replaces the one with the same [name]. The config is
     * stored on the server only; answers never include it.
     */
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiVpnAddServer(
        name: String,
        config: String,
    ): AkatsukiVpnStatus {
        val vpn = suwayomi.tachidesk.akatsuki.vpn.VpnManager
        val server = vpn.servers.add(name, config)
        vpn.configTest(server)?.let { problem ->
            server.file.delete()
            throw IllegalArgumentException(problem)
        }
        // the first server of a running VPN: connect now instead of at the next retry
        if (AkatsukiSettings.value.vpnEnabled && vpn.current == null) vpn.start()
        return currentVpnStatus()
    }

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiVpnRemoveServer(name: String): AkatsukiVpnStatus {
        val vpn = suwayomi.tachidesk.akatsuki.vpn.VpnManager
        val wasCurrent = vpn.current == name
        vpn.servers.remove(name)
        if (wasCurrent && AkatsukiSettings.value.vpnEnabled) vpn.switchNow(null, "$name was removed")
        return currentVpnStatus()
    }

    /** Switches VPN server now: to [name], or to the next one when it is null. Answers once the switch is done. */
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiVpnSwitch(name: String? = null): CompletableFuture<AkatsukiVpnStatus> =
        future {
            val job =
                suwayomi.tachidesk.akatsuki.vpn.VpnManager
                    .switchNow(name)
            kotlinx.coroutines.withTimeoutOrNull(60_000) { job?.join() }
            currentVpnStatus()
        }

    /** Asks the server's updater to install the newest release; the server restarts when it is done. */
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiUpdateServer(): AkatsukiServerUpdate =
        suwayomi.tachidesk.akatsuki.ServerSelfUpdate
            .request()
            .toType()

    /** Replaces the sync API key; devices set up with the old one must be set up again. */
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiResetSyncKey(): AkatsukiSyncHost =
        AkatsukiSyncHost(
            path = "/api/sync",
            apiKey =
                suwayomi.tachidesk.akatsuki.sync.SyncHost
                    .resetApiKey(),
        )

    /** Checks GitHub for a newer FlareSolverr now. Returns the version it switched to, or null. */
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_SETTINGS)
    fun akatsukiUpdateFlareSolverr(): CompletableFuture<String?> =
        future {
            FlareSolverrManager.checkForUpdate()
        }

    data class AkatsukiEnsureMangaInput(
        val sourceId: Long,
        val url: String,
        val title: String,
        val thumbnailUrl: String? = null,
    )

    /**
     * Returns the server manga id for a source url, creating a bare entry when the server does not know it yet.
     * The app keeps the source url as its key, so its library survives a server database reset.
     */
    @RequireAuth
    fun akatsukiEnsureManga(input: AkatsukiEnsureMangaInput): Int {
        val existing =
            transaction {
                MangaTable
                    .select(MangaTable.id)
                    .where { (MangaTable.sourceReference eq input.sourceId) and (MangaTable.url eq input.url) }
                    .firstOrNull()
                    ?.get(MangaTable.id)
                    ?.value
            }
        if (existing != null) return existing

        val manga =
            SManga.create().apply {
                url = input.url
                title = input.title
                thumbnail_url = input.thumbnailUrl
            }
        return MangasPage(listOf(manga), false).insertOrUpdate(input.sourceId).first()
    }

    /**
     * Records that the series in [fromMangaIds] moves to [toMangaId] (a migration that is starting, in the web UI or
     * the app), so the other clients move their own entry across in one step. Returns the recorded entries.
     */
    @RequireAuth
    fun akatsukiRecordMigration(
        fromMangaIds: List<Int>,
        toMangaId: Int,
    ): List<AkatsukiMigration> {
        val places =
            transaction {
                MangaTable
                    .select(MangaTable.id, MangaTable.sourceReference, MangaTable.url)
                    .where { MangaTable.id inList (fromMangaIds + toMangaId) }
                    .associate {
                        it[MangaTable.id].value to
                            suwayomi.tachidesk.akatsuki.MigrationLog
                                .Place(it[MangaTable.sourceReference], it[MangaTable.url])
                    }
            }
        val to = places[toMangaId] ?: return emptyList()
        return suwayomi.tachidesk.akatsuki.MigrationLog
            .record(fromMangaIds.mapNotNull { places[it] }, to)
            .map(::AkatsukiMigration)
    }

    /** The app reports that the user finished a challenge for [host]. */
    @RequireAuth
    fun akatsukiChallengeSolved(host: String): Boolean {
        CloudflareChallenges.markSolved(host)
        return true
    }

    @RequireAuth
    fun akatsukiDismissChallenge(host: String): Boolean {
        CloudflareChallenges.dismiss(host)
        return true
    }

    data class AkatsukiSourceExtensionResult(
        val sourceId: Long,
        val status: ExtensionsForSources.AkatsukiExtensionInstallStatus,
        val extensionName: String?,
    )

    /**
     * Installs the extensions that provide the given source ids, using the server's extension repositories.
     * The app calls this when it moves a library restored from a backup onto the server.
     */
    @RequireAuth
    @RequirePermissions(UserPermission.INSTALL_EXTENSIONS)
    fun akatsukiInstallExtensionsForSources(sourceIds: List<Long>): CompletableFuture<List<AkatsukiSourceExtensionResult>> =
        future {
            ExtensionsForSources.install(sourceIds).map {
                AkatsukiSourceExtensionResult(it.sourceId, it.status, it.extensionName)
            }
        }
}
