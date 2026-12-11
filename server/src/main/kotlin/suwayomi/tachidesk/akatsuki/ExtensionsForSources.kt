package suwayomi.tachidesk.akatsuki

/*
 * Akatsuki fork additions: install the extensions that provide given source ids.
 *
 * Used when an app library restored from a backup is moved to the server: the app knows only the source ids its
 * manga came from, and each extension repository index lists the source ids every extension provides.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.extension.Extension
import suwayomi.tachidesk.manga.impl.extension.ExtensionStoreService
import suwayomi.tachidesk.manga.impl.extension.ExtensionsList
import suwayomi.tachidesk.manga.model.dataclass.ExtensionInfo
import suwayomi.tachidesk.manga.model.table.SourceTable

object ExtensionsForSources {
    private val logger = KotlinLogging.logger {}

    enum class AkatsukiExtensionInstallStatus {
        /** The source was already available on the server. */
        AVAILABLE,

        /** The extension providing the source was installed now. */
        INSTALLED,

        /** No extension in the server's repositories provides the source. */
        NOT_FOUND,

        /** The extension was found but installing it failed. */
        FAILED,
    }

    data class Result(
        val sourceId: Long,
        val status: AkatsukiExtensionInstallStatus,
        val extensionName: String?,
    )

    /** Maps each source id to the extension that provides it, from the given repository listings. Pure. */
    fun providers(
        sourceIds: Collection<Long>,
        extensions: List<ExtensionInfo>,
    ): Map<Long, ExtensionInfo> {
        val wanted = sourceIds.toSet()
        val result = mutableMapOf<Long, ExtensionInfo>()
        // Prefer the newest version when several repositories list the same source.
        extensions.sortedByDescending { it.versionCode }.forEach { extension ->
            extension.sources.forEach { source ->
                if (source.id in wanted && source.id !in result) result[source.id] = extension
            }
        }
        return result
    }

    suspend fun install(sourceIds: List<Long>): List<Result> {
        if (sourceIds.isEmpty()) return emptyList()
        val available = installedSourceIds(sourceIds)
        val missing = sourceIds.distinct().filterNot { it in available }

        val listings =
            if (missing.isEmpty()) {
                emptyList()
            } else {
                // Makes sure every listed extension has a row, which installing needs.
                ExtensionsList.fetchExtensions()
                ExtensionStoreService.getAndRefresh().flatMap { store ->
                    runCatching { ExtensionStoreService.getExtensions(store) }
                        .onFailure { logger.warn(it) { "Could not read extension store ${store.indexUrl}" } }
                        .getOrDefault(emptyList())
                }
            }
        val providers = providers(missing, listings)

        val installed = mutableMapOf<String, Boolean>()
        providers.values.distinctBy { it.pkgName }.forEach { extension ->
            installed[extension.pkgName] =
                try {
                    Extension.installExtension(extension.pkgName)
                    true
                } catch (e: Exception) {
                    // "already installed" from a concurrent install is fine; the check below decides.
                    logger.warn(e) { "Installing ${extension.pkgName} for a restored library failed" }
                    false
                }
        }
        val nowAvailable = installedSourceIds(sourceIds)

        return sourceIds.distinct().map { id ->
            val provider = providers[id]
            val status =
                when {
                    id in available -> AkatsukiExtensionInstallStatus.AVAILABLE
                    id in nowAvailable -> AkatsukiExtensionInstallStatus.INSTALLED
                    provider == null -> AkatsukiExtensionInstallStatus.NOT_FOUND
                    else -> AkatsukiExtensionInstallStatus.FAILED
                }
            Result(id, status, provider?.name)
        }
    }

    private fun installedSourceIds(ids: List<Long>): Set<Long> =
        transaction {
            SourceTable
                .select(SourceTable.id)
                .where { SourceTable.id inList ids }
                .map { it[SourceTable.id].value }
                .toSet()
        }
}
