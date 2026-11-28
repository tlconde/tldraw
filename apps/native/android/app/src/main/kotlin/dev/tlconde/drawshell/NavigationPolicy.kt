package dev.tlconde.drawshell

/**
 * The navigation policy of SPEC.md section 5, with no Android types so it runs in plain JVM
 * unit tests against `shared/navigation-policy-vectors.json`.
 *
 * URLs are split by hand rather than with `java.net.URI`, because `URI` rejects characters that
 * browsers accept (for example `<` in a `data:` URL) and does not treat `\` as a path separator
 * the way Chromium does for special schemes. Hosts are percent-decoded before matching. Any host
 * this parser cannot read makes the URL unparseable, which every caller treats as BLOCK.
 */
enum class Decision { ALLOW, AUTH_SESSION, EXTERNAL, BLOCK }

object NavigationPolicy {

    const val START_URL = "https://www.tldraw.com/"

    private const val SITE_DOMAIN = "tldraw.com"
    private const val MCP_HOST = "mcp.tldraw.com"
    private const val GOOGLE_AUTH_HOST = "accounts.google.com"

    /** Schemes that must carry an authority (`scheme://host`) to be meaningful. */
    private val HIERARCHICAL_SCHEMES = setOf("http", "https", "ws", "wss", "ftp", "file")

    /** Schemes Chromium treats as "special": `\` ends the authority like `/` does. */
    private val SPECIAL_SCHEMES = setOf("http", "https", "ws", "wss", "ftp", "file")

    /** Schemes whose body is itself a URL whose origin owns the resource. */
    private val NESTED_ORIGIN_SCHEMES = setOf("blob", "filesystem")

    private val SYSTEM_SCHEMES = setOf("mailto", "tel", "sms")

    fun decide(url: String, isMainFrame: Boolean): Decision {
        // Rule 1: unparseable, empty, or hierarchical without a host.
        val parsed = ParsedUrl.parse(url) ?: return Decision.BLOCK

        // Rule 2: the MCP host is blocked for every scheme and frame, including nested origins.
        if (isMcpHost(parsed.host)) return Decision.BLOCK
        val inner = if (parsed.scheme in NESTED_ORIGIN_SCHEMES) ParsedUrl.parse(parsed.body) else null
        if (inner != null && isMcpHost(inner.host)) return Decision.BLOCK

        // Rule 3: subresources and iframes load normally, except local files.
        if (!isMainFrame) {
            return if (parsed.scheme == "file") Decision.BLOCK else Decision.ALLOW
        }

        // Rule 4: main frame, by scheme.
        when (parsed.scheme) {
            "about" -> return Decision.ALLOW
            "blob" -> return if (inner != null && inner.scheme == "https" && isSiteHttps(inner)) {
                Decision.ALLOW
            } else {
                Decision.BLOCK
            }
            in SYSTEM_SCHEMES -> return Decision.EXTERNAL
            "http" -> return Decision.EXTERNAL
            "https" -> Unit
            // data:, javascript:, file:, intent:, filesystem:, and every unknown scheme.
            else -> return Decision.BLOCK
        }

        // Rule 5: Google sign-in leaves the embedded WebView.
        if (parsed.host == GOOGLE_AUTH_HOST) return Decision.AUTH_SESSION

        // Rule 6: the site itself.
        if (isSiteHttps(parsed)) return Decision.ALLOW

        // Rule 7: everything else opens outside the app.
        return Decision.EXTERNAL
    }

    /**
     * True when [url] targets `mcp.tldraw.com` or a subdomain, directly or as the origin of a
     * `blob:`/`filesystem:` URL. False when the URL cannot be read; request interceptors use
     * [shouldBlockRequest], which fails closed instead.
     */
    fun isMcpUrl(url: String): Boolean {
        val parsed = ParsedUrl.parse(url) ?: return false
        if (isMcpHost(parsed.host)) return true
        if (parsed.scheme in NESTED_ORIGIN_SCHEMES) {
            return isMcpHost(ParsedUrl.parse(parsed.body)?.host)
        }
        return false
    }

    /**
     * The request-level block used by `shouldInterceptRequest` for the page and for service
     * workers (SPEC.md section 5). True for the MCP host, and for every request whose URL this
     * parser cannot read, whatever its scheme. Failing closed means a URL spelled in a way the
     * parser does not understand can never slip past the MCP block.
     */
    fun shouldBlockRequest(url: String): Boolean = isMcpUrl(url) || ParsedUrl.parse(url) == null

    /** True for `https` URLs on tldraw.com or a subdomain, with no port or port 443. */
    fun isSiteHttpsUrl(url: String): Boolean {
        val parsed = ParsedUrl.parse(url) ?: return false
        return parsed.scheme == "https" && isSiteHttps(parsed)
    }

    /**
     * True when a hidden popup WebView (`onCreateWindow`) may load [decision] in the one WebView.
     * Android's `onCreateWindow` does not identify which frame opened the popup, so a popup may
     * never authorize `AUTH_SESSION` or `EXTERNAL` hand-off — only an in-app `ALLOW` GET.
     */
    fun isPopupNavigable(decision: Decision, method: String?): Boolean =
        decision == Decision.ALLOW && method == "GET"

    /**
     * The sole Android hand-off gate for leaving the app (`AUTH_SESSION` or `EXTERNAL`).
     * Android's `shouldOverrideUrlLoading` and `onCreateWindow` do not identify which frame
     * initiated a navigation, so neither callback may launch Custom Tabs or the system browser.
     * Only [HandOffBridge], backed by `WebViewCompat.addWebMessageListener`, supplies positive
     * Chromium-certified [isMainFrame] and [sourceOrigin] — the same bar as exports (SPEC.md §5).
     */
    fun canHandOffFromBridge(decision: Decision, isMainFrame: Boolean, sourceOrigin: String?): Boolean {
        if (decision != Decision.AUTH_SESSION && decision != Decision.EXTERNAL) return false
        if (!isMainFrame || sourceOrigin == null) return false
        return isSiteHttpsUrl(sourceOrigin)
    }

    /**
     * Host patterns sent to the dead loopback proxy by [McpNetworkBlock] (reverse bypass: only
     * these hosts use the proxy). Chromium matches bypass rules against the host as written in
     * the canonical URL, which keeps trailing dots, while [isMcpHost] ignores any number of them.
     * The `.*` patterns catch one or more trailing dots (`mcp.tldraw.com..`). They also send
     * unrelated hosts such as `mcp.tldraw.com.example` to the dead proxy, which only makes those
     * hosts unreachable from the app. The single-dot spellings stay listed in case `*` does not
     * match an empty run in some WebView version.
     */
    val MCP_PROXY_HOST_PATTERNS: List<String> = listOf(
        MCP_HOST,
        "*.$MCP_HOST",
        "$MCP_HOST.",
        "*.$MCP_HOST.",
        "$MCP_HOST.*",
        "*.$MCP_HOST.*",
    )

    private fun isSiteHttps(url: ParsedUrl): Boolean {
        val host = url.host ?: return false
        val hostMatches = host == SITE_DOMAIN || host.endsWith(".$SITE_DOMAIN")
        val portMatches = url.port == null || url.port == 443
        return hostMatches && portMatches && !isMcpHost(host)
    }

    /** Blocking ignores every trailing dot, not just one (`mcp.tldraw.com..`). */
    private fun isMcpHost(host: String?): Boolean {
        val bare = host?.trimEnd('.') ?: return false
        return bare == MCP_HOST || bare.endsWith(".$MCP_HOST")
    }

    /** The minimum of a URL the policy needs: scheme, normalised host, port, and opaque body. */
    internal class ParsedUrl(
        val scheme: String,
        /**
         * Percent-decoded, lowercase, one trailing dot removed. Null for opaque URLs such as
         * `mailto:`.
         */
        val host: String?,
        val port: Int?,
        /** Everything after `scheme:`. */
        val body: String,
    ) {
        companion object {
            private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")

            /** What a domain may contain after decoding. Anything else is not read (fails closed). */
            private val HOST_CHARS = Regex("^[a-z0-9._-]+$")

            /**
             * The URL Standard's forbidden domain code points: the forbidden host code points
             * (NUL, tab, LF, CR, space, `#`, `/`, `:`, `<`, `>`, `?`, `@`, `[`, `\`, `]`, `^`, `|`)
             * plus the other C0 controls, `%`, and DEL. Checked after percent-decoding.
             */
            private fun isForbiddenDomainCodePoint(c: Char): Boolean =
                c <= '\u001F' || c == '\u007F' || c in " #%/:<>?@[\\]^|"

            /** Browsers strip leading and trailing C0 controls and spaces before parsing. */
            private fun trimC0(raw: String): String {
                // That is wider than Char.isWhitespace, so the explicit lambda is intended.
                @Suppress("TrimLambda")
                return raw.trim { it <= ' ' }
            }

            /** The lowercase scheme of [raw], or null when it has none that can be read. */
            private fun schemeOf(raw: String): String? {
                val url = trimC0(raw)
                val colon = url.indexOf(':')
                if (colon <= 0) return null
                val schemeText = url.substring(0, colon)
                return if (SCHEME.matches(schemeText)) schemeText.lowercase() else null
            }

            fun parse(raw: String): ParsedUrl? {
                val url = trimC0(raw)
                if (url.isEmpty()) return null
                val scheme = schemeOf(url) ?: return null
                val body = url.substring(url.indexOf(':') + 1)

                val special = scheme in SPECIAL_SCHEMES
                val normalisedBody = if (special) body.replace('\\', '/') else body
                if (!normalisedBody.startsWith("//")) {
                    // Opaque URL (mailto:, about:, data:, blob:, ...). A hierarchical scheme
                    // without an authority has no host: rule 1.
                    return if (scheme in HIERARCHICAL_SCHEMES) null else ParsedUrl(scheme, null, null, body)
                }

                val afterSlashes = normalisedBody.substring(2)
                val authorityEnd = afterSlashes.indexOfFirst { it == '/' || it == '?' || it == '#' }
                    .let { if (it < 0) afterSlashes.length else it }
                val authority = afterSlashes.substring(0, authorityEnd)
                // Userinfo is never the host: the last raw '@' ends it, as in browsers.
                val hostPort = authority.substringAfterLast('@')

                val hostText: String
                val portText: String?
                if (hostPort.startsWith("[")) {
                    val close = hostPort.indexOf(']')
                    if (close < 0) return null
                    hostText = hostPort.substring(0, close + 1)
                    val rest = hostPort.substring(close + 1)
                    portText = when {
                        rest.isEmpty() -> null
                        rest.startsWith(":") -> rest.substring(1)
                        else -> return null
                    }
                    if (!isIpv6Literal(hostText.substring(1, hostText.length - 1))) return null
                } else {
                    val portColon = hostPort.lastIndexOf(':')
                    hostText = if (portColon < 0) hostPort else hostPort.substring(0, portColon)
                    portText = if (portColon < 0) null else hostPort.substring(portColon + 1)
                }

                val port: Int? = when {
                    portText == null || portText.isEmpty() -> null
                    portText.length <= 5 && portText.all { it in '0'..'9' } ->
                        portText.toInt().takeIf { it in 0..65535 } ?: return null
                    else -> return null
                }

                if (hostText.startsWith("[")) {
                    return ParsedUrl(scheme, hostText.lowercase(), port, body)
                }

                // Hosts are percent-decoded before matching, as browsers do (`mcp%2Etldraw.com`
                // is `mcp.tldraw.com`). A delimiter that only appears after decoding makes the
                // host invalid.
                val decoded = percentDecodeUtf8(hostText) ?: return null
                if (decoded.any(::isForbiddenDomainCodePoint)) return null
                var host = decoded.lowercase()
                if (host.endsWith(".")) host = host.dropLast(1)
                if (host.isEmpty()) {
                    // file:///path has an empty host; every other hierarchical URL needs one.
                    return if (scheme == "file" && hostText.isEmpty()) ParsedUrl(scheme, null, port, body) else null
                }
                if (!HOST_CHARS.matches(host)) return null
                return ParsedUrl(scheme, host, port, body)
            }

            /**
             * Decodes `%XX` sequences to bytes and the result as strict UTF-8. A `%` that does
             * not start a valid sequence stays as `%` (and is then rejected as a forbidden code
             * point). Returns null for bytes that are not valid UTF-8.
             */
            private fun percentDecodeUtf8(text: String): String? {
                if (text.indexOf('%') < 0) return text
                val bytes = java.io.ByteArrayOutputStream(text.length)
                var i = 0
                while (i < text.length) {
                    val c = text[i]
                    if (c == '%' && i + 2 < text.length) {
                        val hi = asciiHex(text[i + 1])
                        val lo = asciiHex(text[i + 2])
                        if (hi >= 0 && lo >= 0) {
                            bytes.write(hi * 16 + lo)
                            i += 3
                            continue
                        }
                    }
                    val end = if (Character.isHighSurrogate(c) && i + 1 < text.length) i + 2 else i + 1
                    bytes.write(text.substring(i, end).toByteArray(Charsets.UTF_8))
                    i = end
                }
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                return try {
                    decoder.decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
                } catch (_: java.nio.charset.CharacterCodingException) {
                    null
                }
            }

            /**
             * True for the text between `[` and `]` when it is an IPv6 address: up to eight
             * groups of one to four hex digits, at most one `::`, and optionally a dotted IPv4
             * address as the final 32 bits (the last group of the text, never followed by `::`).
             */
            internal fun isIpv6Literal(text: String): Boolean {
                if (text.isEmpty()) return false
                val doubleColon = text.indexOf("::")
                if (doubleColon >= 0 && text.indexOf("::", doubleColon + 1) >= 0) return false
                val head = if (doubleColon >= 0) text.substring(0, doubleColon) else text
                val tail = if (doubleColon >= 0) text.substring(doubleColon + 2) else ""
                val headGroups = if (head.isEmpty()) emptyList() else head.split(':')
                val tailGroups = if (tail.isEmpty()) emptyList() else tail.split(':')
                val all = headGroups + tailGroups
                // With `::`, the final 32 bits are the last group after it; `1.2.3.4::` ends in
                // zero groups, so its dotted part is not at the end.
                val lastIsFinal = doubleColon < 0 || tailGroups.isNotEmpty()
                var count = 0
                for ((index, group) in all.withIndex()) {
                    val isFinal = lastIsFinal && index == all.lastIndex
                    count += when {
                        isFinal && group.contains('.') -> if (isIpv4(group)) 2 else return false
                        group.length in 1..4 && group.all { asciiHex(it) >= 0 } -> 1
                        else -> return false
                    }
                }
                return if (doubleColon >= 0) count <= 7 else count == 8
            }

            /** Like `Character.digit(c, 16)`, but ASCII only: no full-width or other digits. */
            internal fun asciiHex(c: Char): Int = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> -1
            }

            private fun isIpv4(text: String): Boolean {
                val parts = text.split('.')
                return parts.size == 4 && parts.all { part ->
                    part.length in 1..3 && part.all { it in '0'..'9' } &&
                        part.toInt() <= 255 && (part.length == 1 || part[0] != '0')
                }
            }
        }
    }
}
