package com.flowconnect.vpn

import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import com.flowconnect.vpn.data.model.ConnectionState
import com.flowconnect.vpn.data.model.DiagnosticStatus
import com.flowconnect.vpn.data.model.ProtocolType
import com.flowconnect.vpn.data.model.SubscriptionSyncStatus
import com.flowconnect.vpn.data.model.SwitchMode
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.updater.AutoRefreshEngine
import com.flowconnect.vpn.updater.ConfigLinkParser
import com.flowconnect.vpn.updater.DirectNetworkClient
import com.flowconnect.vpn.updater.FetchPath
import com.flowconnect.vpn.updater.RetryBackoffSchedule
import com.flowconnect.vpn.updater.SubscriptionFallbackManager
import com.flowconnect.vpn.updater.SyncResult
import com.flowconnect.vpn.vpn.AutoSwitchEngine
import com.flowconnect.vpn.vpn.ConnectOutcome
import com.flowconnect.vpn.vpn.RealDelayTester
import com.flowconnect.vpn.vpn.VpnStateMachine
import com.flowconnect.vpn.vpn.XrayConfigGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException

class FlowConnectCoreTests {

    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun b64UrlNoPad(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    // =========================================================================
    // 1. EXACT RETRY BACKOFF SCHEDULE & AUTO-REFRESH ENGINE TESTS
    // =========================================================================

    @Test
    fun testExactRetryBackoffSequenceAndCycleReset() {
        val schedule = RetryBackoffSchedule()

        // Must match: 10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300 (5m cooldown) -> 10 -> 20 -> ...
        val expectedDelays = listOf(
            10L, 20L, 40L, 80L, 160L, 320L, 300L,
            10L, 20L, 40L, 80L, 160L, 320L, 300L,
            10L, 20L
        )
        val expectedCooldownFlags = listOf(
            false, false, false, false, false, false, true,
            false, false, false, false, false, false, true,
            false, false
        )

        val actualDelays = mutableListOf<Long>()
        val actualCooldowns = mutableListOf<Boolean>()
        repeat(expectedDelays.size) {
            val step = schedule.nextStep()
            actualDelays.add(step.delaySeconds)
            actualCooldowns.add(step.isCooldown)
        }

        assertEquals(expectedDelays, actualDelays)
        assertEquals(expectedCooldownFlags, actualCooldowns)

        // Reset on success returns cleanly to 10s
        schedule.reset()
        assertEquals(0, schedule.currentStepIndex())
        assertEquals(10L, schedule.nextDelaySeconds())
        assertEquals(20L, schedule.nextDelaySeconds())
    }

    @Test
    fun testAutoRefreshEngineExecutesExactBackoffAndResetsOnSuccess() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val recordedSleeps = CopyOnWriteArrayList<Long>()
            val attempts = AtomicInteger(0)
            val sub = SubscriptionEntity(id = 42L, name = "TestSub", primaryUrl = "https://example.com/sub")

            // Fail 9 attempts (initial + 10, 20, 40, 80, 160, 320, 300, 10, 20), succeed on 10th!
            val engine = AutoRefreshEngine(
                scope = testScope,
                isPhysicalOnline = { true },
                attemptSync = { _, _ ->
                    val n = attempts.incrementAndGet()
                    if (n <= 9) {
                        SyncResult.Failure("HTTP 502 (Bad Gateway)")
                    } else {
                        SyncResult.Success(sub, nodeCount = 5, usedUrl = sub.primaryUrl, usedDirectNetwork = true)
                    }
                },
                sleepSeconds = { seconds, onTick ->
                    recordedSleeps.add(seconds)
                    onTick(seconds)
                    onTick(0L)
                }
            )

            val job = engine.triggerRefresh(subscriptionId = 42L, triggeredByResetOrWatchdog = true)
            job.join()

            // Exactly 9 delays before the 10th (successful) attempt:
            // 10 -> 20 -> 40 -> 80 -> 160 -> 320 -> 300 (cooldown) -> 10 -> 20
            assertEquals(
                listOf(10L, 20L, 40L, 80L, 160L, 320L, 300L, 10L, 20L),
                recordedSleeps.toList()
            )
            assertEquals(10, attempts.get())
            // Backoff must be reset cleanly to step 0 (10s) and status IDLE after success
            assertEquals(0, engine.scheduleFor(42L).currentStepIndex())
            assertEquals(SubscriptionSyncStatus.IDLE, engine.status.value.status)
            assertNull(engine.status.value.lastError)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    fun testAutoRefreshEnginePausesWhenOfflineAndResetsBackoffOnInternetReturn() = runBlocking {
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val online = AtomicBoolean(true)
            val recordedSleeps = CopyOnWriteArrayList<Long>()
            val attempts = AtomicInteger(0)
            val pausedReached = CompletableDeferred<Unit>()
            val sub = SubscriptionEntity(id = 7L, name = "OfflineTest", primaryUrl = "https://example.com/sub")

            val engine = AutoRefreshEngine(
                scope = testScope,
                isPhysicalOnline = { online.get() },
                attemptSync = { _, _ ->
                    when (attempts.incrementAndGet()) {
                        1 -> SyncResult.Failure("Timeout 1") // sleeps 10s
                        2 -> {
                            // Internet drops during 2nd failure -> must pause offline instead of sleeping 20s
                            online.set(false)
                            SyncResult.Failure("Offline")
                        }
                        3 -> SyncResult.Failure("First fail after reconnect") // backoff reset -> must sleep 10s!
                        else -> SyncResult.Success(sub, 3, sub.primaryUrl, true)
                    }
                },
                sleepSeconds = { seconds, onTick ->
                    recordedSleeps.add(seconds)
                    onTick(seconds)
                    onTick(0L)
                }
            )

            val job = engine.triggerRefresh(subscriptionId = 7L, triggeredByResetOrWatchdog = true)

            // Wait until engine enters PAUSED_OFFLINE
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                if (engine.status.value.status == SubscriptionSyncStatus.PAUSED_OFFLINE) {
                    pausedReached.complete(Unit)
                    break
                }
                delay(10L)
            }
            assertTrue("Engine should pause in PAUSED_OFFLINE when physical internet drops", pausedReached.isCompleted)

            // Bring internet back -> must reset backoff to 10s and resume immediately!
            online.set(true)
            engine.notifyPhysicalInternetRestored()
            job.join()

            // First fail slept 10s, 2nd went offline (no 20s sleep), after reconnect 3rd fail slept 10s (reset!), 4th succeeded
            assertEquals(listOf(10L, 10L), recordedSleeps.toList())
            assertEquals(4, attempts.get())
            assertEquals(SubscriptionSyncStatus.IDLE, engine.status.value.status)
        } finally {
            testScope.cancel()
        }
    }

    // =========================================================================
    // 2. SUBSCRIPTION URL NORMALIZATION, PARSING & ERROR HANDLING TESTS
    // =========================================================================

    @Test
    fun testSubscriptionUrlNormalizationHandlesWhitespaceHttpUnderscoresFragmentsAndDeepLinks() {
        // Leading/trailing whitespace & newlines + http:// cleartext allowed
        val httpClean = SubscriptionFallbackManager.normalizeUrlDetailed("  \n http://sub_1.example.com:8080/api/sub?token=abc#My%20Profile%20سرور \n ")
        assertNotNull(httpClean)
        assertEquals("http://sub_1.example.com:8080/api/sub?token=abc", httpClean!!.fetchUrl)
        assertEquals("sub_1.example.com", httpClean.host)
        assertEquals("My Profile سرور", httpClean.fragmentName)

        // Multi-line message pasted from Telegram with Persian label before URL
        val telegramPaste = "🔥 اشتراک جدید شما:\nhttps://panel.my_domain.org/sub/xyz123#پروفایل اصلی\nموفق باشید"
        val extracted = SubscriptionFallbackManager.normalizeUrlDetailed(telegramPaste)
        assertNotNull(extracted)
        assertEquals("https://panel.my_domain.org/sub/xyz123", extracted!!.fetchUrl)
        assertEquals("پروفایل اصلی", extracted.fragmentName)

        // v2rayng:// deep-link wrapper
        val v2rayLink = "v2rayng://install-sub?url=https%3A%2F%2Fsub.example.net%2Ftoken"
        assertEquals("https://sub.example.net/token", SubscriptionFallbackManager.normalizeUrl(v2rayLink))

        // sub:// base64 wrapper
        val subWrapped = "sub://${b64UrlNoPad("https://mirror.example.io/get/123")}"
        assertEquals("https://mirror.example.io/get/123", SubscriptionFallbackManager.normalizeUrl(subWrapped))

        // Invalid garbage must return null (never crash)
        assertNull(SubscriptionFallbackManager.normalizeUrl("   "))
        assertNull(SubscriptionFallbackManager.normalizeUrl("hello world not a url"))

        // Direct Base64 config payload detection
        val rawVless = "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls#DirectNode"
        assertTrue(SubscriptionFallbackManager.containsDirectConfigs(b64(rawVless)))
        assertTrue(SubscriptionFallbackManager.containsDirectConfigs("Label:\n$rawVless"))
    }

    @Test
    fun testVlessRealityWsGrpcXhttpAndExactRemarkPreservation() {
        val vlessReality =
            "vless://11111111-2222-3333-4444-555555555555@example.com:443" +
                "?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com" +
                "&fp=chrome&pbk=PUBKEY123&sid=abcd1234&spx=%2Ftest&type=tcp#My%20Custom+Node%20%D8%B3%D8%B1%D9%88%D8%B1"
        val vlessNoRemark =
            "vless://11111111-2222-3333-4444-555555555555@[2001:db8::1]:8443?type=ws&security=tls&path=%2Fws%3Fed%3D2048&host=cdn.example.com"
        val vlessGrpc =
            "vless://11111111-2222-3333-4444-555555555555@grpc.example.com:443?type=grpc&security=tls&serviceName=mySvc&authority=auth.example.com#GRPC-Gun"
        val vlessXhttp =
            "vless://11111111-2222-3333-4444-555555555555@xhttp.example.com:443?type=splithttp&security=tls&path=%2Fx&mode=packet-up&host=x.example.com#XHTTP-Node"

        val nodes = ConfigLinkParser.parseSubscriptionPayload(
            subscriptionId = 1L,
            rawPayload = "\uFEFF$vlessReality\n$vlessNoRemark\n$vlessGrpc\n$vlessXhttp"
        )
        assertEquals(4, nodes.size)

        // Exact original remark preserved (zero location/country guessing!)
        assertEquals("My Custom+Node سرور", nodes[0].name)
        assertEquals(ProtocolType.VLESS, nodes[0].protocol)
        assertEquals("example.com", nodes[0].address)
        assertEquals(443, nodes[0].port)

        // Empty remark falls back strictly to host:port
        assertEquals("2001:db8::1:8443", nodes[1].name)
        assertEquals("2001:db8::1", nodes[1].address)
        assertEquals(8443, nodes[1].port)

        assertEquals("GRPC-Gun", nodes[2].name)
        assertEquals("XHTTP-Node", nodes[3].name)
    }

    @Test
    fun testVmessTrojanAndShadowsocksParsing() {
        val vmessJson = """{"v":"2","ps":"  Exact VMess Name  ","add":"vm.example.com","port":443,"id":"aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee","aid":0,"scy":"auto","net":"ws","type":"none","host":"vm.example.com","path":"/v","tls":"tls","sni":null,"fp":"chrome"}"""
        val vmessUri = "vmess://${b64(vmessJson)}"
        val trojanUri = "trojan://secretPass%21@tr.example.com:443?security=tls&sni=tr.example.com&type=tcp#Trojan%20One"
        val ssSip002 = "ss://${b64UrlNoPad("aes-256-gcm:myPass:word")}@ss1.example.com:8388#SS-SIP002"
        val ssLegacy = "ss://${b64("chacha20-ietf-poly1305:legacyPass@ss2.example.com:9000")}#SS-Legacy"

        val payload = "\uFEFF" + b64UrlNoPad("$vmessUri\n$trojanUri\n$ssSip002\n$ssLegacy")
        val nodes = ConfigLinkParser.parseSubscriptionPayload(7L, payload)

        assertEquals(4, nodes.size)
        assertEquals("Exact VMess Name", nodes[0].name)
        assertEquals(ProtocolType.VMESS, nodes[0].protocol)
        assertEquals(443, nodes[0].port)

        assertEquals("Trojan One", nodes[1].name)
        assertEquals(ProtocolType.TROJAN, nodes[1].protocol)

        assertEquals("SS-SIP002", nodes[2].name)
        assertEquals(ProtocolType.SHADOWSOCKS, nodes[2].protocol)
        assertEquals("ss1.example.com", nodes[2].address)
        assertEquals(8388, nodes[2].port)

        assertEquals("SS-Legacy", nodes[3].name)
        assertEquals("ss2.example.com", nodes[3].address)
        assertEquals(9000, nodes[3].port)
    }

    @Test
    fun testHumanReadableFetchErrorFormattingAndHtmlRejection() {
        assertTrue(DirectNetworkClient.looksLikeHtmlErrorPage("<!DOCTYPE html><html><body>502 Bad Gateway</body></html>"))
        assertTrue(DirectNetworkClient.looksLikeHtmlErrorPage("<html><head><title>403 Forbidden</title></head></html>"))
        assertFalse(DirectNetworkClient.looksLikeHtmlErrorPage("vless://uuid@host:443#node"))

        assertTrue(
            DirectNetworkClient.formatHumanReadableError(UnknownHostException("sub.test"), "https://sub.test/abc")
                .contains("DNS error", ignoreCase = true)
        )
        assertTrue(
            DirectNetworkClient.formatHumanReadableError(SocketTimeoutException("timeout"), "https://sub.test/abc")
                .contains("timed out", ignoreCase = true)
        )
        assertTrue(
            DirectNetworkClient.formatHumanReadableError(SSLHandshakeException("CertPathValidatorException"), "https://sub.test/abc")
                .contains("SSL/TLS", ignoreCase = true)
        )
    }

    // =========================================================================
    // 3. XRAY v26.12+ CONFIG GENERATOR SCHEMA & REAL XRAY BINARY VALIDATION
    // =========================================================================

    private val validRealityPbk = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" // 32 zero bytes in RawURLEncoding Base64

    @Test
    fun testXrayConfigGeneratorFullTunnelSchemaAndRoutingValidity() {
        val realityUri =
            "vless://11111111-2222-3333-4444-555555555555@example.com:443" +
                "?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com" +
                "&fp=chrome&pbk=$validRealityPbk&sid=abcd&spx=%2F&type=tcp#R1"
        val node = ConfigLinkParser.parseSingleUri(1L, realityUri, 0)!!
        val settings = UserSettings(
            iranDirectEnabled = true,
            bypassLanEnabled = true,
            fakeDnsEnabled = true,
            fragmentEnabled = true,
            muxEnabled = true
        )

        val fullJson = XrayConfigGenerator.generateConfigJson(
            node = node,
            settings = settings,
            hasGeoIp = false,
            hasGeoSite = false,
            forDelayTestOnly = false
        )
        val root = JSONObject(fullJson)

        // 1. Native tun inbound with port=0, name=xray0, MTU=1500
        val inbounds = root.getJSONArray("inbounds")
        val tunInbound = (0 until inbounds.length()).map { inbounds.getJSONObject(it) }
            .firstOrNull { it.getString("protocol") == "tun" }
        assertNotNull("Missing native Xray tun inbound!", tunInbound)
        assertEquals(0, tunInbound!!.getInt("port"))
        assertEquals(1500, tunInbound.getJSONObject("settings").getInt("MTU"))
        assertEquals("xray0", tunInbound.getJSONObject("settings").getString("name"))

        // 2. DNS-out outbound + TUN port 53 interception rule
        val outboundsArr = root.getJSONArray("outbounds")
        val outbounds = (0 until outboundsArr.length()).map { outboundsArr.getJSONObject(it) }
        assertTrue(outbounds.any { it.getString("tag") == "dns-out" && it.getString("protocol") == "dns" })

        val rulesArr = root.getJSONObject("routing").getJSONArray("rules")
        val ruleObjs = (0 until rulesArr.length()).map { rulesArr.getJSONObject(it) }
        assertTrue(ruleObjs.any { it.getString("outboundTag") == "dns-out" && it.optInt("port", -1) == 53 })

        // 3. Must NOT emit invalid port "0-65535" or root-only SO_MARK "mark"
        assertFalse("Must not emit invalid port 0-65535", fullJson.contains("0-65535"))
        val fragmentOutbound = outbounds.firstOrNull { it.getString("tag") == "fragment" }
        assertNotNull(fragmentOutbound)
        assertFalse(
            "Fragment sockopt must NOT set SO_MARK on non-root Android",
            fragmentOutbound!!.getJSONObject("streamSettings").getJSONObject("sockopt").has("mark")
        )

        // 4. FakeDNS pool present & missing geo files not referenced
        assertTrue(root.has("fakedns"))
        assertFalse(fullJson.contains("geoip:ir"))
        assertFalse(fullJson.contains("geosite:ir"))
        assertFalse(fullJson.contains("geoip:private"))

        // 5. VLESS Reality + flat settings (NO legacy vnext!) + NO mux/multiplex
        val proxy = outbounds[0]
        assertFalse("Must NOT attach legacy top-level mux", proxy.has("mux"))
        val proxySettings = proxy.getJSONObject("settings")
        assertFalse("Xray v26.12 removed settings.vnext!", proxySettings.has("vnext"))
        assertFalse("VLESS Reality/Vision must not attach multiplex", proxySettings.has("multiplex"))
        assertEquals("example.com", proxySettings.getString("address"))
        assertEquals(443, proxySettings.getInt("port"))
        assertEquals("11111111-2222-3333-4444-555555555555", proxySettings.getString("id"))
        assertEquals("none", proxySettings.getString("encryption"))
        assertEquals("xtls-rprx-vision", proxySettings.getString("flow"))

        val reality = proxy.getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals(validRealityPbk, reality.getString("publicKey"))
        assertEquals("abcd", reality.getString("shortId"))
        assertEquals("/", reality.getString("spiderX"))
        assertEquals("www.microsoft.com", reality.getString("serverName"))
    }

    @Test
    fun testXrayConfigGeneratorValidForAllProtocolsAndSanitizesEdgeCases() {
        val pbkWithStdBase64 = "+++///AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val uris = listOf(
            "vless://11111111-2222-3333-4444-555555555555@10.0.0.2:8080?type=tcp&security=none&flow=xtls-rprx-vision&headerType=none#VLESS-TCP-NONE",
            "vless://11111111-2222-3333-4444-555555555555@tls.example.com:443?type=tcp&security=tls&sni=tls.example.com&allowInsecure=1&fp=chrome#VLESS-TCP-TLS",
            "vless://11111111-2222-3333-4444-555555555555@ws.example.com:443?type=ws&security=tls&path=%2Fws&host=cdn.example.com&flow=xtls-rprx-vision&allowInsecure=true#VLESS-WS-TLS",
            "vless://11111111-2222-3333-4444-555555555555@r1.example.com:443?type=tcp&security=reality&sni=www.microsoft.com&fp=chrome&pbk=$pbkWithStdBase64&sid=abc&spx=test&flow=xtls-rprx-vision#VLESS-REALITY-TCP",
            "vless://11111111-2222-3333-4444-555555555555@xh.example.com:443?type=xhttp&security=reality&sni=www.microsoft.com&fp=firefox&pbk=$validRealityPbk&sid=abcd1234&path=%2Fxh&mode=packet-up&flow=xtls-rprx-vision#VLESS-REALITY-XHTTP",
            "vless://11111111-2222-3333-4444-555555555555@g.example.com:443?type=grpc&security=tls&serviceName=svc#VLESS-GRPC",
            "vmess://${b64("""{"v":"2","ps":"V1","add":"c.example.com","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","net":"ws","path":"/ws","host":"c.example.com","tls":"tls","sni":null,"allowInsecure":"1"}""")}",
            "trojan://pass%2B123@d.example.com:443?security=tls&sni=d.example.com&allowInsecure=1#T1",
            "ss://${b64UrlNoPad("aes-256-gcm:secret:pass")}@e.example.com:8388#SS-SIP002-AES",
            "ss://${b64("chacha20-ietf-poly1305:legacyPass@f.example.com:9000")}#SS-Legacy-ChaCha",
            "ss://chacha20-ietf-poly1305:my%40Pass%2B1@g.example.com:8388#SS-SIP002-Plain"
        )

        val settings = UserSettings(fakeDnsEnabled = true, fragmentEnabled = false)

        for (uri in uris) {
            val node = ConfigLinkParser.parseSingleUri(1L, uri, 0)
            assertNotNull("Failed to parse URI: $uri", node)
            val delayJson = XrayConfigGenerator.generateConfigJson(
                node = node!!,
                settings = settings,
                forDelayTestOnly = true
            )
            val root = JSONObject(delayJson)
            assertFalse("Delay test config must not contain inbounds", root.has("inbounds"))
            assertFalse("Delay test config must not contain routing", root.has("routing"))
            assertFalse("Delay test config must not contain fakedns", root.has("fakedns"))
            assertEquals("Fragment OFF should produce exactly 1 outbound", 1, root.getJSONArray("outbounds").length())
            val proxy = root.getJSONArray("outbounds").getJSONObject(0)
            assertEquals("proxy", proxy.getString("tag"))
            val proxySettings = proxy.getJSONObject("settings")
            assertFalse("Must NEVER emit removed settings.vnext ($uri)", proxySettings.has("vnext"))
            assertFalse("Must NEVER emit removed settings.servers ($uri)", proxySettings.has("servers"))
            assertFalse("Must NEVER emit removed allowInsecure ($uri)", delayJson.contains("allowInsecure"))
            assertFalse("Fragment OFF must NEVER emit dialerProxy ($uri)", delayJson.contains("dialerProxy"))

            val fullJson = XrayConfigGenerator.generateConfigJson(
                node = node,
                settings = settings,
                hasGeoIp = true,
                hasGeoSite = true,
                forDelayTestOnly = false
            )
            val fullRoot = JSONObject(fullJson)
            assertTrue(fullRoot.has("inbounds"))
            assertTrue(fullRoot.has("outbounds"))
            assertTrue(fullRoot.has("routing"))
        }

        // Verify VLESS-TCP security=none strips flow and omits tcpSettings when headerType=none
        val tcpNoneNode = ConfigLinkParser.parseSingleUri(1L, uris[0], 0)!!
        val tcpNoneProxy = JSONObject(
            XrayConfigGenerator.generateConfigJson(tcpNoneNode, settings, forDelayTestOnly = true)
        ).getJSONArray("outbounds").getJSONObject(0)
        assertFalse("flow must NEVER be emitted on security=none", tcpNoneProxy.getJSONObject("settings").has("flow"))
        assertFalse("tcpSettings must NEVER be emitted for headerType=none", tcpNoneProxy.getJSONObject("streamSettings").has("tcpSettings"))

        // Verify WS uses clean "host" field without conflicting "headers" and strips flow
        val wsNode = ConfigLinkParser.parseSingleUri(1L, uris[2], 0)!!
        val wsProxy = JSONObject(
            XrayConfigGenerator.generateConfigJson(wsNode, settings, forDelayTestOnly = true)
        ).getJSONArray("outbounds").getJSONObject(0)
        assertFalse("flow must NEVER be emitted on WS", wsProxy.getJSONObject("settings").has("flow"))
        val wsObj = wsProxy.getJSONObject("streamSettings").getJSONObject("wsSettings")
        assertEquals("cdn.example.com", wsObj.getString("host"))
        assertFalse(wsObj.has("headers"))

        // Verify REALITY-TCP normalizes standard Base64 pbk (+,/,=) -> RawURLEncoding, odd sid -> even hex, spx -> /test
        val realityTcpNode = ConfigLinkParser.parseSingleUri(1L, uris[3], 0)!!
        val realityObj = JSONObject(
            XrayConfigGenerator.generateConfigJson(realityTcpNode, settings, forDelayTestOnly = true)
        ).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals("---___AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", realityObj.getString("publicKey"))
        assertEquals("abc0", realityObj.getString("shortId"))
        assertEquals("/test", realityObj.getString("spiderX"))

        // Verify REALITY-XHTTP strips flow even when present in URI
        val xhttpNode = ConfigLinkParser.parseSingleUri(1L, uris[4], 0)!!
        val xhttpProxy = JSONObject(
            XrayConfigGenerator.generateConfigJson(xhttpNode, settings, forDelayTestOnly = true)
        ).getJSONArray("outbounds").getJSONObject(0)
        assertFalse("flow must NEVER be emitted on xhttp", xhttpProxy.getJSONObject("settings").has("flow"))
        assertEquals("packet-up", xhttpProxy.getJSONObject("streamSettings").getJSONObject("xhttpSettings").getString("mode"))

        // Verify SS SIP002 plaintext URL-decoded password (my@Pass+1)
        val ssPlainNode = ConfigLinkParser.parseSingleUri(1L, uris[10], 0)!!
        val ssPlainSettings = JSONObject(
            XrayConfigGenerator.generateConfigJson(ssPlainNode, settings, forDelayTestOnly = true)
        ).getJSONArray("outbounds").getJSONObject(0).getJSONObject("settings")
        assertEquals("chacha20-ietf-poly1305", ssPlainSettings.getString("method"))
        assertEquals("my@Pass+1", ssPlainSettings.getString("password"))

        // Verify gRPC gun mode does NOT force multiMode = true
        val grpcNode = ConfigLinkParser.parseSingleUri(1L, uris[5], 0)!!
        val grpcSettings = JSONObject(
            XrayConfigGenerator.generateConfigJson(grpcNode, settings, forDelayTestOnly = true)
        ).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("grpcSettings")
        assertFalse(grpcSettings.getBoolean("multiMode"))
    }

    @Test
    fun testDummyInfoNodesSkippedCleanlyInAutoSwitch() {
        val dummyNode = ConfigLinkParser.parseSingleUri(
            1L,
            "vless://00000000-0000-0000-0000-000000000000@127.0.0.1:443?type=tcp&security=none#28102-88.44GB%20Left",
            0
        )!!.copy(id = 10L, latencyMs = ServerNodeEntity.LATENCY_UNTESTED)
        val realNode = ConfigLinkParser.parseSingleUri(
            1L,
            "vless://11111111-2222-3333-4444-555555555555@real.example.com:443?type=tcp&security=reality&sni=www.microsoft.com&fp=chrome&pbk=$validRealityPbk&sid=abcd#Real-Server",
            1
        )!!.copy(id = 11L, latencyMs = ServerNodeEntity.LATENCY_UNTESTED)

        assertTrue(XrayConfigGenerator.isDummyInfoNode(dummyNode))
        assertFalse(XrayConfigGenerator.isDummyInfoNode(realNode))
        assertTrue(XrayConfigGenerator.isUsableProxyNode(realNode))

        val decision = AutoSwitchEngine.evaluate(
            nodes = listOf(dummyNode, realNode),
            currentNodeId = -1L,
            mode = SwitchMode.AUTO_FASTEST,
            forceFailover = false
        )
        assertTrue(decision.shouldSwitch)
        assertEquals(realNode.id, decision.targetNode?.id)
    }

    @Test
    fun testAllGeneratedConfigsPassRealXrayBinaryValidation() {
        val xrayBin = File("/tmp/xray")
        if (!xrayBin.exists() || !xrayBin.canExecute()) {
            // Skip external binary execution in environments without /tmp/xray (e.g. GitHub Actions)
            return
        }

        val assetDir = listOf(
            File("src/main/assets"),
            File("app/src/main/assets"),
            File("/tmp/xray_2612_dir")
        ).firstOrNull { File(it, "geoip.dat").exists() && File(it, "geosite.dat").exists() }
        val hasGeo = assetDir != null && File(assetDir, "geosite.dat").length() > 1_000_000L

        val testCases = listOf(
            "VLESS-TCP-none" to "vless://11111111-2222-3333-4444-555555555555@10.0.0.2:8080?encryption=none&type=tcp&security=none&headerType=none#VLESS-TCP-None",
            "VLESS-TCP-tls" to "vless://11111111-2222-3333-4444-555555555555@tls.example.com:443?encryption=none&type=tcp&security=tls&sni=tls.example.com&fp=chrome&allowInsecure=1#VLESS-TCP-TLS",
            "VLESS-WS-tls" to "vless://11111111-2222-3333-4444-555555555555@ws.example.com:443?encryption=none&type=ws&security=tls&path=%2Fws%3Fed%3D2048&host=cdn.example.com&sni=cdn.example.com&fp=chrome&allowInsecure=1#VLESS-WS-TLS",
            "VLESS-REALITY-TCP" to "vless://11111111-2222-3333-4444-555555555555@r1.example.com:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com&fp=chrome&pbk=$validRealityPbk&sid=abcd1234&spx=%2Ftest&type=tcp#VLESS-REALITY-TCP",
            "VLESS-REALITY-XHTTP" to "vless://11111111-2222-3333-4444-555555555555@xh.example.com:443?encryption=none&security=reality&sni=www.microsoft.com&fp=firefox&pbk=$validRealityPbk&sid=abcd&path=%2Fxhttp&mode=auto&type=xhttp#VLESS-REALITY-XHTTP",
            "SS-TCP-SIP002-AES" to "ss://${b64UrlNoPad("aes-256-gcm:MySecretPass123")}@ss1.example.com:8388#SS-SIP002-AES",
            "SS-TCP-Legacy-ChaCha" to "ss://${b64("chacha20-ietf-poly1305:LegacyPass456@ss2.example.com:9000")}#SS-Legacy-ChaCha",
            "SS-TCP-SIP002-Plain" to "ss://chacha20-ietf-poly1305:pass%40word%2B1@ss3.example.com:8388#SS-SIP002-Plain",
            "VMess-WS-TLS" to "vmess://${b64("""{"v":"2","ps":"VMess-WS","add":"vm.example.com","port":443,"id":"11111111-2222-3333-4444-555555555555","aid":0,"scy":"auto","net":"ws","type":"none","host":"vm.example.com","path":"/vm","tls":"tls","sni":"vm.example.com","fp":"chrome","allowInsecure":"1"}""")}",
            "Trojan-TCP-TLS" to "trojan://SuperSecret%21Pass@tr.example.com:443?security=tls&sni=tr.example.com&type=tcp&fp=chrome&allowInsecure=1#Trojan-TLS"
        )

        var validatedCount = 0
        for ((label, uri) in testCases) {
            val node = ConfigLinkParser.parseSingleUri(1L, uri, 0)!!
            for (fragmentEnabled in listOf(false, true)) {
                for (forDelayTestOnly in listOf(false, true)) {
                    val settings = UserSettings(
                        iranDirectEnabled = true,
                        bypassLanEnabled = true,
                        fakeDnsEnabled = !forDelayTestOnly && fragmentEnabled,
                        fragmentEnabled = fragmentEnabled,
                        muxEnabled = !fragmentEnabled
                    )
                    val json = XrayConfigGenerator.generateConfigJson(
                        node = node,
                        settings = settings,
                        hasGeoIp = hasGeo,
                        hasGeoSite = hasGeo,
                        forDelayTestOnly = forDelayTestOnly
                    )
                    val tmpFile = File.createTempFile("xray_test_${label}_", ".json")
                    try {
                        tmpFile.writeText(json)
                        val pb = ProcessBuilder(xrayBin.absolutePath, "run", "-test", "-c", tmpFile.absolutePath)
                        pb.redirectErrorStream(true)
                        if (assetDir != null) {
                            pb.environment()["XRAY_LOCATION_ASSET"] = assetDir.absolutePath
                        }
                        val proc = pb.start()
                        val output = proc.inputStream.bufferedReader().readText()
                        val exitCode = proc.waitFor()
                        assertEquals(
                            "xray run -test FAILED for $label (fragment=$fragmentEnabled, delayOnly=$forDelayTestOnly):\n$output\nJSON:\n$json",
                            0,
                            exitCode
                        )
                        validatedCount++
                    } finally {
                        tmpFile.delete()
                    }
                }
            }
        }
        assertEquals(testCases.size * 4, validatedCount)
    }

    // =========================================================================
    // 4. VPN STATE MACHINE (ZERO DEADLOCK, INSTANT DISCONNECT, 12s TIMEOUT)
    // =========================================================================

    @Test
    fun testVpnStateMachineDisconnectInterruptsHungConnectImmediatelyWithoutDeadlock() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            assertEquals(12_000L, AppConfig.CONNECT_TIMEOUT_MS)
            assertEquals(2_000L, AppConfig.CORE_STOP_TIMEOUT_MS)

            val tunClosed = AtomicBoolean(false)
            val coreStopped = AtomicBoolean(false)
            val serviceStopped = AtomicBoolean(false)
            val connectStarted = CompletableDeferred<Unit>()

            val sm = VpnStateMachine(
                scope = scope,
                connectTimeoutMs = 12_000L,
                coreStopTimeoutMs = 500L,
                closeTunImmediate = { tunClosed.set(true) },
                stopCoreBlocking = {
                    delay(20L)
                    coreStopped.set(true)
                },
                onServiceStopped = { serviceStopped.set(true) }
            )

            // Launch a connect that hangs indefinitely
            sm.startConnect {
                connectStarted.complete(Unit)
                delay(60_000L)
                ConnectOutcome.Failed("Should have been cancelled")
            }

            connectStarted.await()
            assertEquals(ConnectionState.CONNECTING, sm.currentSnapshot().connectionState)
            assertTrue(sm.currentSnapshot().canDisconnect)

            // Tap Disconnect MID-CONNECTING -> must NEVER deadlock and must complete immediately!
            val startMs = System.currentTimeMillis()
            val disconnectJob = sm.disconnectNow()
            disconnectJob.join()
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue("Disconnect mid-connecting should finish promptly (took ${elapsedMs}ms)", elapsedMs < 1_000L)
            assertEquals(ConnectionState.DISCONNECTED, sm.currentSnapshot().connectionState)
            assertTrue(tunClosed.get())
            assertTrue(coreStopped.get())
            assertTrue(serviceStopped.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testVpnStateMachineDisconnectCompletesEvenWhenNativeStopLoopHangsForever() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val tunClosed = AtomicBoolean(false)
            val serviceStopped = AtomicBoolean(false)

            val sm = VpnStateMachine(
                scope = scope,
                connectTimeoutMs = 5_000L,
                coreStopTimeoutMs = 150L,
                closeTunImmediate = { tunClosed.set(true) },
                stopCoreBlocking = {
                    // Simulate a wedged Go StopLoop() call that never returns
                    delay(60_000L)
                },
                onServiceStopped = { serviceStopped.set(true) }
            )

            sm.startConnect {
                delay(60_000L)
                ConnectOutcome.Failed("hung")
            }
            delay(30L)
            assertEquals(ConnectionState.CONNECTING, sm.currentSnapshot().connectionState)

            val startMs = System.currentTimeMillis()
            sm.disconnectNow().join()
            val elapsedMs = System.currentTimeMillis() - startMs

            assertTrue("Disconnect must respect coreStopTimeoutMs (took ${elapsedMs}ms)", elapsedMs < 1_000L)
            assertTrue(tunClosed.get())
            assertTrue(serviceStopped.get())
            assertEquals(ConnectionState.DISCONNECTED, sm.currentSnapshot().connectionState)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testVpnStateMachineConnectTimeoutCleanlyTearsDownAndReturnsToDisconnected() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val tunClosed = AtomicBoolean(false)
            val coreStopped = AtomicBoolean(false)
            val serviceStopped = AtomicBoolean(false)

            val sm = VpnStateMachine(
                scope = scope,
                connectTimeoutMs = 200L, // Deterministic fast test of the 12s timeout mechanism
                coreStopTimeoutMs = 200L,
                closeTunImmediate = { tunClosed.set(true) },
                stopCoreBlocking = { coreStopped.set(true) },
                onServiceStopped = { serviceStopped.set(true) }
            )

            val job = sm.startConnect {
                delay(5_000L) // Exceeds timeout
                ConnectOutcome.Failed("never reached")
            }
            job.join()

            val snap = sm.currentSnapshot()
            assertEquals(ConnectionState.DISCONNECTED, snap.connectionState)
            assertEquals(DiagnosticStatus.CONNECTION_FAILED, snap.diagnosticStatus)
            assertNotNull(snap.errorMessage)
            assertTrue(snap.errorMessage!!.contains("timed out", ignoreCase = true))
            assertTrue(tunClosed.get())
            assertTrue(coreStopped.get())
            assertTrue(serviceStopped.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun testVpnStateMachineFullConnectedLifecycle() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val node = ServerNodeEntity(
                id = 99L,
                subscriptionId = 1L,
                protocol = ProtocolType.VLESS,
                rawUri = "vless://uuid@example.com:443#Node-A",
                name = "Node-A",
                address = "example.com",
                port = 443
            )
            val readyCalled = AtomicBoolean(false)

            val sm = VpnStateMachine(
                scope = scope,
                connectTimeoutMs = 2_000L,
                coreStopTimeoutMs = 200L,
                closeTunImmediate = {},
                stopCoreBlocking = {},
                onConnectedReady = { server, ping ->
                    assertEquals("Node-A", server.name)
                    assertEquals(118, ping)
                    readyCalled.set(true)
                }
            )

            sm.startConnect {
                delay(25L)
                ConnectOutcome.Connected(node, 118)
            }.join()

            assertTrue(readyCalled.get())
            assertEquals(ConnectionState.CONNECTED, sm.currentSnapshot().connectionState)
            assertEquals("Node-A", sm.currentSnapshot().activeServer?.name)
            assertEquals(118, sm.currentSnapshot().activePingMs)

            sm.disconnectNow().join()
            assertEquals(ConnectionState.DISCONNECTED, sm.currentSnapshot().connectionState)
            assertNull(sm.currentSnapshot().activeServer)
        } finally {
            scope.cancel()
        }
    }

    // =========================================================================
    // 5. DUAL-PATH FETCH ORDER, AUTO-SWITCH & PING SORTING TESTS
    // =========================================================================

    @Test
    fun testDualPathFetchOrderAndCandidateMirrorBuilding() {
        assertEquals(
            listOf(FetchPath.SYSTEM_DEFAULT, FetchPath.DIRECT_PHYSICAL),
            DirectNetworkClient.resolveFetchOrder(isOwnVpnActive = false, directBypassEnabled = true)
        )
        assertEquals(
            listOf(FetchPath.DIRECT_PHYSICAL, FetchPath.LOCAL_PROXY, FetchPath.SYSTEM_DEFAULT),
            DirectNetworkClient.resolveFetchOrder(isOwnVpnActive = true, directBypassEnabled = true)
        )

        val sub = SubscriptionEntity(
            name = "Test",
            primaryUrl = "https://sub.example.org/sub/token123",
            backupUrls = listOf("http://198.51.100.10:8080/sub/token123"),
            lastSuccessfulUrl = "https://example.org/sub/token123"
        )
        val urlsWithMirrors = SubscriptionFallbackManager.buildCandidateUrls(sub, autoGenerateMirrors = true)
        assertEquals("https://example.org/sub/token123", urlsWithMirrors[0])
        assertEquals("https://sub.example.org/sub/token123", urlsWithMirrors[1])
        assertEquals("http://198.51.100.10:8080/sub/token123", urlsWithMirrors[2])
        assertTrue(urlsWithMirrors.contains("http://example.org/sub/token123"))

        // With autoGenerateMirrors = false, only explicit URLs are queried (zero phantom mirror timeouts)
        val urlsExplicitOnly = SubscriptionFallbackManager.buildCandidateUrls(sub, autoGenerateMirrors = false)
        assertEquals(
            listOf(
                "https://example.org/sub/token123",
                "https://sub.example.org/sub/token123",
                "http://198.51.100.10:8080/sub/token123"
            ),
            urlsExplicitOnly
        )
    }

    @Test
    fun testPingSortingAndAutoSwitchModes() {
        val nodes = listOf(
            ServerNodeEntity(id = 1, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u1", name = "Timeout", address = "1.1.1.1", port = 443, latencyMs = ServerNodeEntity.LATENCY_TIMEOUT, sortOrder = 0),
            ServerNodeEntity(id = 2, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u2", name = "Slow", address = "1.1.1.2", port = 443, latencyMs = 420, sortOrder = 1),
            ServerNodeEntity(id = 3, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u3", name = "Untested", address = "1.1.1.3", port = 443, latencyMs = ServerNodeEntity.LATENCY_UNTESTED, sortOrder = 2),
            ServerNodeEntity(id = 4, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u4", name = "Fast", address = "1.1.1.4", port = 443, latencyMs = 95, sortOrder = 3)
        )

        val sorted = RealDelayTester.sortNodesByPing(nodes)
        assertEquals(listOf("Fast", "Slow", "Untested", "Timeout"), sorted.map { it.name })

        // AUTO_FASTEST switches from 420ms to 95ms (-325ms >= 250ms hysteresis)
        val smartDecision = AutoSwitchEngine.evaluate(nodes, currentNodeId = 2L, mode = SwitchMode.AUTO_FASTEST, forceFailover = false)
        assertTrue(smartDecision.shouldSwitch)
        assertEquals(4L, smartDecision.targetNode?.id)

        // FAILOVER_ONLY stays on healthy 420ms node when forceFailover = false
        val stableDecision = AutoSwitchEngine.evaluate(nodes, currentNodeId = 2L, mode = SwitchMode.FAILOVER_ONLY, forceFailover = false)
        assertFalse(stableDecision.shouldSwitch)

        // MANUAL_LOCK stays on node 2 even if slower
        val lockDecision = AutoSwitchEngine.evaluate(nodes, currentNodeId = 2L, mode = SwitchMode.MANUAL_LOCK, forceFailover = false)
        assertFalse(lockDecision.shouldSwitch)
    }
}
