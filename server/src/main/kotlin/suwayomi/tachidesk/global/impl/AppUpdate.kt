package suwayomi.tachidesk.global.impl

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import suwayomi.tachidesk.akatsuki.vpn.DirectFirst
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

    suspend fun checkUpdate(): List<UpdateDataClass> {
        val latest =
            json
                .parseToJsonElement(
                    // Akatsuki: not through the source VPN, whose shared exits GitHub rate-limits
                    DirectFirst.request { client ->
                        client
                            .newCall(GET(LATEST_RELEASE_URL))
                            .awaitSuccess()
                            .body
                            .string()
                    },
                ).jsonObject
        // The WebUI shows an update when this tag differs from the server's version, which is our release tag
        val update =
            UpdateDataClass(
                "Stable",
                latest["tag_name"]!!.jsonPrimitive.content,
                latest["html_url"]!!.jsonPrimitive.content,
            )
        // The WebUI picks the entry whose channel matches the build type, so answer for both
        return listOf(update, update.copy(channel = "Preview"))
    }
}
