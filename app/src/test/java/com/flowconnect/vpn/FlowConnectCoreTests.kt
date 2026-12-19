package com.flowconnect.vpn

import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.local.entity.SubscriptionEntity
import com.flowconnect.vpn.data.model.ProtocolType
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.updater.ConfigLinkParser
import com.flowconnect.vpn.updater.DirectNetworkClient
import com.flowconnect.vpn.updater.FetchPath
import com.flowconnect.vpn.updater.SubscriptionFallbackManager
import com.flowconnect.vpn.vpn.RealDelayTester
import com.flowconnect.vpn.vpn.XrayConfigGenerator
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class FlowConnectCoreTests {

    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun b64UrlNoPad(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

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

        // Exact original remark preserved (including literal '+' and Persian characters, zero location rewriting)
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

        // Wrap entire subscription in URL-safe unpadded Base64 + BOM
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
    fun testXrayConfigGeneratorFullTunnelHasNativeTunInboundAndValidProtocols() {
        val realityUri =
            "vless://11111111-2222-3333-4444-555555555555@example.com:443" +
                "?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com" +
                "&fp=chrome&pbk=PUBKEY123&sid=abcd&spx=%2F&type=tcp#R1"
        val node = ConfigLinkParser.parseSingleUri(1L, realityUri, 0)!!
        val settings = UserSettings(
            iranDirectEnabled = true,
            bypassLanEnabled = true,
            fakeDnsEnabled = true,
            fragmentEnabled = false
        )

        val fullJson = XrayConfigGenerator.generateConfigJson(
            node = node,
            settings = settings,
            hasGeoIp = false,
            hasGeoSite = false,
            forDelayTestOnly = false
        )
        val root = JsonParser.parseString(fullJson).asJsonObject

        // Must have native tun inbound + socks-in + http-in
        val inbounds = root.getAsJsonArray("inbounds")
        assertNotNull(inbounds)
        val tunInbound = inbounds.map { it.asJsonObject }.firstOrNull { it.get("protocol").asString == "tun" }
        assertNotNull("Missing native Xray tun inbound!", tunInbound)
        assertEquals(1500, tunInbound!!.getAsJsonObject("settings").get("MTU").asInt)
        assertEquals("xray0", tunInbound.getAsJsonObject("settings").get("name").asString)

        // FakeDNS pool must be present when fakeDnsEnabled = true
        assertTrue(root.has("fakedns"))

        // Routing must NOT reference geoip:ir or geosite:ir when hasGeoIp/hasGeoSite are false
        assertFalse(fullJson.contains("geoip:ir"))
        assertFalse(fullJson.contains("geosite:ir"))
        assertFalse(fullJson.contains("geoip:private"))

        // Verify Reality fields
        val proxy = root.getAsJsonArray("outbounds")[0].asJsonObject
        assertEquals("vless", proxy.get("protocol").asString)
        val reality = proxy.getAsJsonObject("streamSettings").getAsJsonObject("realitySettings")
        assertEquals("PUBKEY123", reality.get("publicKey").asString)
        assertEquals("abcd", reality.get("shortId").asString)
        assertEquals("/", reality.get("spiderX").asString)
        assertEquals("www.microsoft.com", reality.get("serverName").asString)
    }

    @Test
    fun testXrayConfigGeneratorDelayTestConfigIsMinimalAndValidForAllProtocols() {
        val uris = listOf(
            "vless://11111111-2222-3333-4444-555555555555@a.example.com:443?type=grpc&security=tls&serviceName=svc#G1",
            "vless://11111111-2222-3333-4444-555555555555@b.example.com:443?type=xhttp&security=tls&path=%2Fxh&mode=stream-up#X1",
            "vmess://${b64("""{"v":"2","ps":"V1","add":"c.example.com","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","net":"ws","path":"/ws","host":"c.example.com","tls":"tls","sni":null}""")}",
            "trojan://pass123@d.example.com:443?security=tls&sni=d.example.com#T1",
            "ss://${b64UrlNoPad("aes-256-gcm:secret")}@e.example.com:8388#S1"
        )
        val settings = UserSettings(fakeDnsEnabled = true)

        for (uri in uris) {
            val node = ConfigLinkParser.parseSingleUri(1L, uri, 0)!!
            val delayJson = XrayConfigGenerator.generateConfigJson(
                node = node,
                settings = settings,
                forDelayTestOnly = true
            )
            val root = JsonParser.parseString(delayJson).asJsonObject
            assertFalse("Delay test config must not contain inbounds", root.has("inbounds"))
            assertFalse("Delay test config must not contain routing", root.has("routing"))
            assertFalse("Delay test config must not contain fakedns", root.has("fakedns"))
            assertEquals(1, root.getAsJsonArray("outbounds").size())
            assertEquals("proxy", root.getAsJsonArray("outbounds")[0].asJsonObject.get("tag").asString)
        }

        // Verify gRPC gun mode does NOT force multiMode = true
        val grpcNode = ConfigLinkParser.parseSingleUri(1L, uris[0], 0)!!
        val grpcJson = JsonParser.parseString(
            XrayConfigGenerator.generateConfigJson(grpcNode, settings, forDelayTestOnly = true)
        ).asJsonObject
        val grpcSettings = grpcJson.getAsJsonArray("outbounds")[0].asJsonObject
            .getAsJsonObject("streamSettings").getAsJsonObject("grpcSettings")
        assertFalse(grpcSettings.get("multiMode").asBoolean)
    }

    @Test
    fun testDualPathFetchOrderAndCandidateMirrorBuilding() {
        // When FlowConnect VPN is OFF (including when another VPN is active): SYSTEM_DEFAULT first!
        assertEquals(
            listOf(FetchPath.SYSTEM_DEFAULT, FetchPath.DIRECT_PHYSICAL),
            DirectNetworkClient.resolveFetchOrder(isOwnVpnActive = false, directBypassEnabled = true)
        )
        // When FlowConnect VPN is ON with directBypass: DIRECT_PHYSICAL first, then LOCAL_PROXY, then SYSTEM_DEFAULT
        assertEquals(
            listOf(FetchPath.DIRECT_PHYSICAL, FetchPath.LOCAL_PROXY, FetchPath.SYSTEM_DEFAULT),
            DirectNetworkClient.resolveFetchOrder(isOwnVpnActive = true, directBypassEnabled = true)
        )
        // HTML error detection
        assertTrue(DirectNetworkClient.looksLikeHtmlErrorPage("<!DOCTYPE html><html><body>502 Bad Gateway</body></html>"))
        assertFalse(DirectNetworkClient.looksLikeHtmlErrorPage("vless://uuid@host:443#node"))

        val sub = SubscriptionEntity(
            name = "Test",
            primaryUrl = "https://sub.example.org/sub/token123",
            backupUrls = listOf("http://198.51.100.10:8080/sub/token123"),
            lastSuccessfulUrl = "https://example.org/sub/token123"
        )
        val urls = SubscriptionFallbackManager.buildCandidateUrls(sub, autoGenerateMirrors = true)
        assertEquals("https://example.org/sub/token123", urls[0])
        assertEquals("https://sub.example.org/sub/token123", urls[1])
        assertEquals("http://198.51.100.10:8080/sub/token123", urls[2])
        assertTrue(urls.contains("http://example.org/sub/token123"))
    }

    @Test
    fun testPingSortingRanksHealthyAboveUntestedAboveTimeout() {
        val nodes = listOf(
            ServerNodeEntity(id = 1, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u1", name = "Timeout", address = "1.1.1.1", port = 443, latencyMs = ServerNodeEntity.LATENCY_TIMEOUT, sortOrder = 0),
            ServerNodeEntity(id = 2, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u2", name = "Slow", address = "1.1.1.2", port = 443, latencyMs = 420, sortOrder = 1),
            ServerNodeEntity(id = 3, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u3", name = "Untested", address = "1.1.1.3", port = 443, latencyMs = ServerNodeEntity.LATENCY_UNTESTED, sortOrder = 2),
            ServerNodeEntity(id = 4, subscriptionId = 1, protocol = ProtocolType.VLESS, rawUri = "u4", name = "Fast", address = "1.1.1.4", port = 443, latencyMs = 95, sortOrder = 3)
        )

        val sorted = RealDelayTester.sortNodesByPing(nodes)
        assertEquals(listOf("Fast", "Slow", "Untested", "Timeout"), sorted.map { it.name })
    }
}
