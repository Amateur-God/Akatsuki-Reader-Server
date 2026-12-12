package suwayomi.tachidesk.global.controller

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.http.ContentType
import io.javalin.http.HttpStatus
import io.javalin.http.RedirectResponse
import io.javalin.websocket.WsConfig
import suwayomi.tachidesk.global.impl.WebView
import suwayomi.tachidesk.graphql.types.AuthMode
import suwayomi.tachidesk.i18n.LocalizationHelper
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.getAttribute
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.user.UnauthorizedException
import suwayomi.tachidesk.server.user.requireUser
import suwayomi.tachidesk.server.util.ServerSubpath
import suwayomi.tachidesk.server.util.handler
import suwayomi.tachidesk.server.util.queryParam
import suwayomi.tachidesk.server.util.withOperation
import java.net.URLEncoder
import java.util.Locale

/** The close the WebView page answers with its login form (Webview.kte). */
internal const val WEBVIEW_UNAUTHORIZED_CODE = 1011
internal const val WEBVIEW_UNAUTHORIZED_REASON = "Unauthorized"

object WebViewController {
    val webview =
        handler(
            queryParam<String?>("lang"),
            documentWith = {
                withOperation {
                    summary("WebView")
                    description("Opens and browses WebView")
                }
            },
            behaviorOf = { ctx, lang ->
                // intentionally not user-protected, this pages handles login by itself in UI_LOGIN mode
                // for SIMPLE_LOGIN, we need to manually redirect to make this work
                // for BASIC_AUTH, JavalinSetup already handles this
                if (serverConfig.authMode.value == AuthMode.SIMPLE_LOGIN) {
                    try {
                        ctx.getAttribute(Attribute.TachideskUser).requireUser()
                    } catch (_: UnauthorizedException) {
                        val loginPath = ServerSubpath.maybeAddAsPrefix("/login.html")
                        val url =
                            "$loginPath?redirect=" +
                                URLEncoder.encode(ctx.path() + (ctx.queryString()?.let { "?" + it } ?: ""), Charsets.UTF_8)
                        ctx.header("Location", url)
                        throw RedirectResponse(HttpStatus.SEE_OTHER)
                    }
                }
                val locale: Locale = LocalizationHelper.ctxToLocale(ctx, lang)
                ctx.contentType(ContentType.TEXT_HTML)
                ctx.render(
                    "Webview.jte",
                    mapOf(
                        "locale" to locale,
                    ),
                )
            },
            withResults = { mime<String>(HttpStatus.OK, "text/html") },
        )

    fun webviewWS(ws: WsConfig) {
        ws.onConnect { ctx ->
            // Akatsuki: refuse a socket that isn't logged in yet with a close, not an uncaught exception and stack trace.
            // Webview.kte shows its login form only for 1011 "Unauthorized", the close an uncaught exception gave.
            if (runCatching { ctx.getAttribute(Attribute.TachideskUser).requireUser() }.isFailure) {
                ctx.closeSession(WEBVIEW_UNAUTHORIZED_CODE, WEBVIEW_UNAUTHORIZED_REASON)
                return@onConnect
            }
            WebView.addClient(ctx)
        }
        ws.onMessage { ctx ->
            WebView.handleRequest(ctx)
        }
        ws.onClose { ctx ->
            WebView.removeClient(ctx)
        }
    }
}
