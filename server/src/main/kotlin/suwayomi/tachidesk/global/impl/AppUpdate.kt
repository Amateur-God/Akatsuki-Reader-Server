package suwayomi.tachidesk.global.impl

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import suwayomi.tachidesk.manga.impl.util.network.await
import suwayomi.tachidesk.server.generated.BuildConfig
import uy.kohesive.injekt.injectLazy

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

data class UpdateDataClass(
    /** [channel] mirrors [suwayomi.tachidesk.server.BuildConfig.BUILD_TYPE] */
    val channel: String,
    val tag: String,
    val url: String,
)

object AppUpdate {
    // Akatsuki: check our own releases, not upstream Suwayomi's
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/Amateur-God/Akatsuki-Reader-Server/releases/latest"

    private val json: Json by injectLazy()
    private val network: NetworkHelper by injectLazy()

    suspend fun checkUpdate(): List<UpdateDataClass> {
        val latest =
            json
                .parseToJsonElement(
                    network.client
                        .newCall(GET(LATEST_RELEASE_URL))
                        .await()
                        .body
                        .string(),
                ).jsonObject
        val update =
            updateFor(
                latestTag = latest["tag_name"]!!.jsonPrimitive.content,
                latestUrl = latest["html_url"]!!.jsonPrimitive.content,
                installedRelease = BuildConfig.AKATSUKI_RELEASE,
                installedVersion = BuildConfig.VERSION,
            )
        // The WebUI picks the entry whose channel matches the build type, so answer for both
        return listOf(update.copy(channel = "Stable"), update.copy(channel = "Preview"))
    }

    /**
     * The WebUI shows an update when the reported tag differs from the server's version string
     * (v2.4.<commit count>), which never matches a release tag. So report the installed version
     * itself when the installed release is the latest.
     */
    fun updateFor(
        latestTag: String,
        latestUrl: String,
        installedRelease: String,
        installedVersion: String,
    ): UpdateDataClass =
        if (latestTag == installedRelease) {
            UpdateDataClass("Stable", installedVersion, latestUrl)
        } else {
            UpdateDataClass("Stable", latestTag, latestUrl)
        }
}
