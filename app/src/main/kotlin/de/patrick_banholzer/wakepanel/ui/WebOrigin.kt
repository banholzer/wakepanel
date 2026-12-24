// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Patrick Banholzer

package de.patrick_banholzer.wakepanel.ui

import java.net.URI

/** Compares web origins (scheme, host, port), to give the microphone to the dashboard only. */
object WebOrigin {
    fun same(a: String?, b: String?): Boolean {
        val first = of(a) ?: return false
        return first == of(b)
    }

    private fun of(url: String?): Triple<String, String, Int>? {
        val uri = runCatching { URI(url.orEmpty().trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val port = when {
            uri.port != -1 -> uri.port
            scheme == "https" -> 443
            scheme == "http" -> 80
            else -> return null
        }
        return Triple(scheme, host, port)
    }
}
