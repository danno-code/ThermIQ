package com.thermiq.android.network

import java.net.URI

/**
 * Normalizes user-entered internal and external server addresses into HTTP(S) base URLs.
 */
object EndpointNormalizer {
    const val DEFAULT_INTERNAL_PORT = 8080
    const val DEFAULT_EXTERNAL_PORT = 8081

    /**
     * Splits a raw text field on commas, semicolons, or newlines into non-blank host entries.
     */
    fun parseInternalHosts(raw: String): List<String> =
        raw.split(',', ';', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /**
     * Normalizes internal host entries into base URLs.
     * - Entries without a scheme default to `http://`.
     * - Entries without an explicit port default to `:8080`.
     * - Trailing slashes are stripped and duplicates removed while preserving order.
     */
    fun normalizeInternalCandidates(entries: List<String>): List<String> {
        val result = LinkedHashSet<String>()
        for (rawEntry in entries) {
            val parsed = parseUrl(rawEntry) ?: continue
            val port = if (parsed.explicitPort != null) parsed.explicitPort else DEFAULT_INTERNAL_PORT
            result.add(formatBaseUrl(parsed.scheme, parsed.host, port, parsed.path))
        }
        return result.toList()
    }

    /**
     * Normalizes the external read-only fallback address.
     * - Returns an empty list if blank.
     * - Entries without a scheme default to `http://`.
     * - If an explicit port is provided, returns that single normalized URL.
     * - If no explicit port is provided, returns `[withPort8081, withoutCustomPort]` in order
     *   so direct ThermIQ `:8081` listeners and port-forwarded/reverse-proxied hosts both work.
     */
    fun normalizeExternalCandidates(rawExternal: String): List<String> {
        val trimmed = rawExternal.trim()
        if (trimmed.isEmpty()) return emptyList()
        val parsed = parseUrl(trimmed) ?: return emptyList()
        val result = LinkedHashSet<String>()
        if (parsed.explicitPort != null) {
            result.add(formatBaseUrl(parsed.scheme, parsed.host, parsed.explicitPort, parsed.path))
        } else {
            result.add(formatBaseUrl(parsed.scheme, parsed.host, DEFAULT_EXTERNAL_PORT, parsed.path))
            result.add(formatBaseUrl(parsed.scheme, parsed.host, null, parsed.path))
        }
        return result.toList()
    }

    private data class ParsedEndpoint(
        val scheme: String,
        val host: String,
        val explicitPort: Int?,
        val path: String,
    )

    private fun parseUrl(rawInput: String): ParsedEndpoint? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null

        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return null
        }

        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port.takeIf { it in 1..65535 }
        val normalizedPath = uri.rawPath.orEmpty().trimEnd('/')

        return ParsedEndpoint(
            scheme = scheme,
            host = host,
            explicitPort = port,
            path = normalizedPath,
        )
    }

    private fun formatBaseUrl(scheme: String, host: String, port: Int?, path: String): String {
        val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        val portPart = port?.let { ":$it" }.orEmpty()
        return "$scheme://$formattedHost$portPart$path"
    }
}
