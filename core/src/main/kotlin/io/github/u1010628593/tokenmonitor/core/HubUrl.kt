package io.github.u1010628593.tokenmonitor.core

import java.net.URI
import java.net.URISyntaxException

fun normalizeHubUrl(raw: String): String? {
    val uri = try {
        URI(raw.trim())
    } catch (_: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (scheme != "https" && !(scheme == "http" && host == "127.0.0.1")) return null
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    if (uri.port != -1 && uri.port !in 1..65535) return null
    val port = if (uri.port == -1) "" else ":${uri.port}"
    val path = uri.rawPath.orEmpty().trimEnd('/')
    if (path.isNotEmpty() && !path.matches(Regex("(/[a-zA-Z0-9_~.-]+)+"))) return null
    if (path.split('/').any { it == "." || it == ".." }) return null
    return "$scheme://$host$port$path"
}
