package dev.tlconde.drawshell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File

/**
 * Asserts every vector in `shared/navigation-policy-vectors.json` (SPEC.md section 5). Gradle
 * passes the file's absolute path as the `drawshell.policyVectors` system property. If the code
 * and the file disagree, the file wins.
 */
@RunWith(Parameterized::class)
class NavigationPolicyVectorsTest(
    @Suppress("unused") private val label: String,
    private val url: String,
    private val mainFrame: Boolean,
    private val expect: Decision,
    private val why: String,
) {
    companion object {
        fun vectorsFile(): File {
            val path = System.getProperty("drawshell.policyVectors")
                ?: error("System property drawshell.policyVectors is not set; run the tests through Gradle")
            return File(path).also { require(it.isFile) { "Vectors file not found: $path" } }
        }

        @Suppress("UNCHECKED_CAST")
        fun loadVectors(): List<Map<String, Any?>> {
            val root = MiniJson.parse(vectorsFile().readText()) as Map<String, Any?>
            val decisions = (root["decisions"] as List<String>).toSet()
            assertEquals(Decision.entries.map { it.name }.toSet(), decisions)
            return root["vectors"] as List<Map<String, Any?>>
        }

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun vectors(): List<Array<Any>> = loadVectors().mapIndexed { index, v ->
            val url = v["url"] as String
            val mainFrame = v["mainFrame"] as Boolean
            val expect = Decision.valueOf(v["expect"] as String)
            val label = "#$index ${if (mainFrame) "main" else "sub"} ${url.take(60)} -> $expect"
            arrayOf(label, url, mainFrame, expect, v["why"] as String)
        }
    }

    @Test
    fun matchesVector() {
        assertEquals("$url (mainFrame=$mainFrame): $why", expect, NavigationPolicy.decide(url, mainFrame))
    }
}

/** Checks that do not belong in the shared file because they cover Android-only glue. */
class NavigationPolicyExtraTest {

    @Test
    fun vectorFileIsNotEmpty() {
        assertTrue(NavigationPolicyVectorsTest.loadVectors().size >= 59)
    }

    @Test
    fun startUrlIsAllowed() {
        assertEquals(Decision.ALLOW, NavigationPolicy.decide(NavigationPolicy.START_URL, true))
    }

    @Test
    fun mcpUrlDetectionForInterceptor() {
        assertTrue(NavigationPolicy.isMcpUrl("https://mcp.tldraw.com/mcp"))
        assertTrue(NavigationPolicy.isMcpUrl("wss://x.MCP.tldraw.com./sse"))
        assertTrue(NavigationPolicy.isMcpUrl("blob:https://mcp.tldraw.com/1234"))
        assertTrue(!NavigationPolicy.isMcpUrl("https://www.tldraw.com/"))
        assertTrue(!NavigationPolicy.isMcpUrl("https://notmcp.tldraw.com/"))
        assertTrue(!NavigationPolicy.isMcpUrl("https://mcp.tldraw.com.evil.example/"))
    }

    @Test
    fun backslashEndsTheAuthorityLikeChromium() {
        // Chromium reads this as host evil.example, so it must not count as tldraw.com.
        assertEquals(Decision.EXTERNAL, NavigationPolicy.decide("https://evil.example\\@www.tldraw.com/", true))
    }

    @Test
    fun malformedHostsAreBlocked() {
        assertEquals(Decision.BLOCK, NavigationPolicy.decide("https://www.tldraw.com:99999/", true))
        assertEquals(Decision.BLOCK, NavigationPolicy.decide("https:www.tldraw.com", true))
        assertEquals(Decision.BLOCK, NavigationPolicy.decide("   ", true))
    }

    @Test
    fun mcpUrlDetectionDecodesAndStripsDots() {
        assertTrue(NavigationPolicy.isMcpUrl("https://mcp%2Etldraw.com/"))
        assertTrue(NavigationPolicy.isMcpUrl("https://%6Dcp.tldraw.com/"))
        assertTrue(NavigationPolicy.isMcpUrl("wss://mcp.tldraw.com.../x"))
        assertTrue(NavigationPolicy.isMcpUrl("https://mcp.tldraw.com:8443/"))
        assertTrue(NavigationPolicy.isMcpUrl("https://user@mcp.tldraw.com/"))
        assertTrue(NavigationPolicy.isMcpUrl("https://www.tldraw.com@mcp.tldraw.com/"))
        assertTrue(NavigationPolicy.isMcpUrl("https:\\\\mcp.tldraw.com\\x"))
        assertFalse(NavigationPolicy.isMcpUrl("https://mcp.tldraw.com@www.tldraw.com/"))
    }

    @Test
    fun interceptorBlocksTheMcpHost() {
        assertTrue(NavigationPolicy.shouldBlockRequest("https://mcp.tldraw.com/mcp"))
        assertTrue(NavigationPolicy.shouldBlockRequest("wss://a.mcp.tldraw.com/sse"))
        assertTrue(NavigationPolicy.shouldBlockRequest("blob:https://mcp.tldraw.com/1234"))
        assertTrue(NavigationPolicy.shouldBlockRequest("https://MCP%2etldraw.com./x"))
    }

    @Test
    fun interceptorFailsClosedOnUnreadableNetworkUrls() {
        // isMcpUrl cannot read these, so it answers false; the interceptor must still block.
        val unreadable = listOf(
            "https://bad host.example/x",
            "https://mcp.tld\traw.com/",
            "https://evil.example%2F.tldraw.com/",
            "https://%zz.example/",
            "https://%C0%AE.example/", // not valid UTF-8 after decoding
            "https://\uFF4Dcp.tldraw.com/", // full-width letter: not read, so blocked
            "http://www.tldraw.com:99999/",
            "ws://[::1/",
            "wss://[zz::1]/",
            "https://[1.2.3.4]/",
            "https://",
            "https:mcp.tldraw.com",
        )
        for (url in unreadable) {
            assertEquals("parser must not read $url", null, NavigationPolicy.ParsedUrl.parse(url))
            assertFalse("isMcpUrl is not the fail-closed check: $url", NavigationPolicy.isMcpUrl(url))
            assertTrue("interceptor must block $url", NavigationPolicy.shouldBlockRequest(url))
        }
    }

    @Test
    fun interceptorBlocksUrlsWithoutAReadableScheme() {
        assertTrue(NavigationPolicy.shouldBlockRequest(""))
        assertTrue(NavigationPolicy.shouldBlockRequest("no-colon-here"))
        assertTrue(NavigationPolicy.shouldBlockRequest("1http://www.tldraw.com/"))
    }

    @Test
    fun interceptorLetsReadableAndNonNetworkUrlsThrough() {
        assertFalse(NavigationPolicy.shouldBlockRequest("https://www.tldraw.com/"))
        assertFalse(NavigationPolicy.shouldBlockRequest("wss://www.tldraw.com/sync"))
        assertFalse(NavigationPolicy.shouldBlockRequest("https://fonts.gstatic.com/s/font.woff2"))
        assertFalse(NavigationPolicy.shouldBlockRequest("https://[2001:db8::1]:8443/"))
        assertFalse(NavigationPolicy.shouldBlockRequest("https://www.tldraw.com%2E/"))
        assertFalse(NavigationPolicy.shouldBlockRequest("data:image/png;base64,AAAA"))
        assertFalse(NavigationPolicy.shouldBlockRequest("blob:https://www.tldraw.com/0b0c"))
        assertFalse(NavigationPolicy.shouldBlockRequest("about:blank"))
    }

    @Test
    fun interceptorBlocksUnreadableUrlsOfEveryScheme() {
        // Not only the network schemes: an unreadable URL is refused whatever its scheme.
        for (url in listOf("ftp://bad host/", "file://bad host/x", "ftp://", "ftp:no-authority", "file://%zz/")) {
            assertEquals("parser must not read $url", null, NavigationPolicy.ParsedUrl.parse(url))
            assertTrue("interceptor must block $url", NavigationPolicy.shouldBlockRequest(url))
        }
    }

    @Test
    fun everyBlockVectorThatCannotBeParsedIsBlockedByTheInterceptor() {
        for (v in NavigationPolicyVectorsTest.loadVectors()) {
            val url = v["url"] as String
            if (NavigationPolicy.ParsedUrl.parse(url) == null) {
                assertTrue("interceptor must block $url", NavigationPolicy.shouldBlockRequest(url))
            }
            if (v["mcp"] == true) assertTrue("interceptor must block $url", NavigationPolicy.shouldBlockRequest(url))
        }
    }

    @Test
    fun percentDecodedHostsMatchTheSite() {
        assertEquals(Decision.ALLOW, NavigationPolicy.decide("https://www%2Etldraw.com/", true))
        assertEquals(Decision.ALLOW, NavigationPolicy.decide("https://%77ww.tldraw.com/", true))
        assertEquals(Decision.BLOCK, NavigationPolicy.decide("https://www.tldraw.com%00/", true))
        assertEquals(Decision.BLOCK, NavigationPolicy.decide("https://www.tldraw.com%25/", true))
    }

    @Test
    fun ipv6Literals() {
        val valid = listOf("::", "::1", "2001:db8::1", "1:2:3:4:5:6:7:8", "::ffff:192.0.2.1", "1:2:3:4:5:6:1.2.3.4", "FE80::1")
        val invalid = listOf("", ":", ":::", "1::2::3", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7", "12345::", "::g", "1.2.3.4",
            "::1.2.3", "::256.1.1.1", "::01.1.1.1", "1:", ":1", "::1%25eth0", "\uFF11::",
            // A dotted IPv4 part must be the final 32 bits.
            "1.2.3.4::", "1:2:3:4:5:1.2.3.4::", "::1.2.3.4:1", "1.2.3.4::1", "1.2.3.4:1::")
        for (text in valid) assertTrue(text, NavigationPolicy.ParsedUrl.isIpv6Literal(text))
        for (text in invalid) assertFalse(text, NavigationPolicy.ParsedUrl.isIpv6Literal(text))
        assertEquals(Decision.EXTERNAL, NavigationPolicy.decide("https://[2001:DB8::1]/", true))
        assertEquals(Decision.BLOCK, NavigationPolicy.decide("https://[.]/", true))
        assertEquals(Decision.BLOCK, NavigationPolicy.decide("https://[::1]x/", true))
    }

    @Test
    fun proxyPatternsCoverTheMcpHostOnly() {
        val patterns = NavigationPolicy.MCP_PROXY_HOST_PATTERNS
        assertEquals(
            listOf(
                "mcp.tldraw.com", "*.mcp.tldraw.com", "mcp.tldraw.com.", "*.mcp.tldraw.com.",
                "mcp.tldraw.com.*", "*.mcp.tldraw.com.*",
            ),
            patterns,
        )
        assertTrue(patterns.none { it.contains("www") || it == "*" || it == "*.tldraw.com" || it.startsWith("*.tldraw") })
        // Every pattern names the MCP host itself before any wildcard suffix.
        assertTrue(patterns.all { it.removePrefix("*.").startsWith("mcp.tldraw.com") })
    }

    @Test
    fun siteHttpsUrlForDownloads() {
        assertTrue(NavigationPolicy.isSiteHttpsUrl("https://www.tldraw.com/export.tldr"))
        assertTrue(!NavigationPolicy.isSiteHttpsUrl("https://mcp.tldraw.com/x"))
        assertTrue(!NavigationPolicy.isSiteHttpsUrl("http://www.tldraw.com/x"))
        assertTrue(!NavigationPolicy.isSiteHttpsUrl("https://example.com/x"))
    }

    @Test
    fun popupsNeverAuthorizeAuthOrExternalHandOff() {
        assertTrue(NavigationPolicy.isPopupNavigable(Decision.ALLOW, "GET"))
        assertFalse(NavigationPolicy.isPopupNavigable(Decision.ALLOW, "POST"))
        assertFalse(NavigationPolicy.isPopupNavigable(Decision.ALLOW, null))
        assertFalse(NavigationPolicy.isPopupNavigable(Decision.AUTH_SESSION, "GET"))
        assertFalse(NavigationPolicy.isPopupNavigable(Decision.EXTERNAL, "GET"))
        assertFalse(NavigationPolicy.isPopupNavigable(Decision.BLOCK, "GET"))
    }

    @Test
    fun handOffBridgeRequiresPositiveTrustedMainFrameIdentity() {
        // Trusted main-frame origins may hand off AUTH_SESSION and EXTERNAL.
        assertTrue(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = true, sourceOrigin = "https://www.tldraw.com"))
        assertTrue(NavigationPolicy.canHandOffFromBridge(Decision.EXTERNAL, isMainFrame = true, sourceOrigin = "https://clerk.tldraw.com"))
        assertTrue(NavigationPolicy.canHandOffFromBridge(Decision.EXTERNAL, isMainFrame = true, sourceOrigin = "https://tldraw.com"))

        // Subframes (even on a trusted tldraw origin!) must never authorize hand-off.
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = false, sourceOrigin = "https://www.tldraw.com"))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = false, sourceOrigin = "https://clerk.tldraw.com"))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.EXTERNAL, isMainFrame = false, sourceOrigin = "https://www.tldraw.com"))

        // Absent or untrusted origins (including MCP host, non-https, non-default port) are refused.
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = true, sourceOrigin = null))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = true, sourceOrigin = ""))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = true, sourceOrigin = "https://evil.example"))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = true, sourceOrigin = "https://mcp.tldraw.com"))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = true, sourceOrigin = "http://www.tldraw.com"))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.AUTH_SESSION, isMainFrame = true, sourceOrigin = "https://www.tldraw.com:8443"))

        // ALLOW and BLOCK never hand off outside the app.
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.ALLOW, isMainFrame = true, sourceOrigin = "https://www.tldraw.com"))
        assertFalse(NavigationPolicy.canHandOffFromBridge(Decision.BLOCK, isMainFrame = true, sourceOrigin = "https://www.tldraw.com"))
    }
}
