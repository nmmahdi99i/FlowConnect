package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ProtocolType
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.updater.ConfigLinkParser
import com.flowconnect.vpn.updater.ConfigLinkParser.optInt
import com.flowconnect.vpn.updater.ConfigLinkParser.optString
import com.flowconnect.vpn.updater.ParsedProxyUri
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

object XrayConfigGenerator {

    private val gson = GsonBuilder().disableHtmlEscaping().create()

    private const val IRAN_DIRECT_DNS = "178.22.122.100"

    private val builtinIranDomains = listOf(
        "domain:ir",
        "domain:shaparak.ir",
        "domain:digikala.com",
        "domain:snapp.ir",
        "domain:snappfood.ir",
        "domain:divar.ir",
        "domain:aparat.com",
        "domain:filimo.com",
        "domain:torob.com",
        "domain:tapsi.ir",
        "domain:sheypoor.com",
        "domain:rubika.ir",
        "domain:eitaa.com",
        "domain:bale.ai",
        "domain:zarinpal.com",
        "domain:blubank.com",
        "domain:bankmellat.ir",
        "domain:bmi.ir",
        "domain:samanbank.ir",
        "domain:pasargadbank.com",
        "domain:tejaratbank.ir",
        "domain:mci.ir",
        "domain:irancell.ir"
    )

    private val privateIpCidrs = listOf(
        "10.0.0.0/8",
        "100.64.0.0/10",
        "127.0.0.0/8",
        "169.254.0.0/16",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "fc00::/7",
        "fe80::/10",
        "::1/128"
    )

    /**
     * Generates a complete Xray configuration JSON for Android runtime.
     * Guarantees geo assets are extracted BEFORE checking hasGeoIp / hasGeoSite.
     */
    fun generate(
        context: Context,
        node: ServerNodeEntity,
        settings: UserSettings,
        forDelayTestOnly: Boolean = false
    ): String {
        val hasGeoIp: Boolean
        val hasGeoSite: Boolean
        if (!forDelayTestOnly) {
            GeoAssetManager.ensureGeoAssetsExtracted(context)
            hasGeoIp = GeoAssetManager.hasGeoIp(context)
            hasGeoSite = GeoAssetManager.hasGeoSite(context)
        } else {
            hasGeoIp = false
            hasGeoSite = false
        }
        return generateConfigJson(
            node = node,
            settings = settings,
            hasGeoIp = hasGeoIp,
            hasGeoSite = hasGeoSite,
            forDelayTestOnly = forDelayTestOnly
        )
    }

    /**
     * Pure JVM-testable Xray JSON generator conforming strictly to Xray-core v26 schema.
     *
     * When [forDelayTestOnly] is true, builds a clean minimal config (log + outbounds only,
     * no inbounds/ports/routing/fakedns) ideal for Libv2ray.measureOutboundDelay().
     *
     * When [forDelayTestOnly] is false, builds a full tunnel config INCLUDING Xray-core's
     * native `protocol: "tun"` inbound (`xray.tun.fd`), `dns-out` DNS interception, and
     * clean TCP/UDP routing rules with zero invalid fields or missing asset references.
     */
    fun generateConfigJson(
        node: ServerNodeEntity,
        settings: UserSettings,
        hasGeoIp: Boolean = false,
        hasGeoSite: Boolean = false,
        forDelayTestOnly: Boolean = false
    ): String {
        val root = JsonObject()

        // 1. Log
        root.add("log", JsonObject().apply {
            addProperty("loglevel", if (!forDelayTestOnly && settings.proModeEnabled) "warning" else "error")
        })

        // 2. Outbounds ("proxy" FIRST so it is Xray's default outbound)
        val outbounds = JsonArray()
        val useFragment = settings.fragmentEnabled
        val proxyOutbound = buildProxyOutbound(node, settings, useFragment)
            ?: throw IllegalArgumentException("Unsupported or malformed server URI: ${node.protocol}")
        outbounds.add(proxyOutbound)

        val proxyUsesFragment = proxyOutbound
            .getAsJsonObject("streamSettings")
            ?.getAsJsonObject("sockopt")
            ?.get("dialerProxy")?.asString == "fragment"

        if (proxyUsesFragment) {
            outbounds.add(buildFragmentOutbound(settings))
        }

        if (forDelayTestOnly) {
            root.add("outbounds", outbounds)
            return gson.toJson(root)
        }

        // 3. Stats & Policy (live traffic counters + v2rayNG-aligned timeouts)
        root.add("stats", JsonObject())
        root.add("policy", JsonObject().apply {
            add("levels", JsonObject().apply {
                add("8", JsonObject().apply {
                    addProperty("handshake", 4)
                    addProperty("connIdle", 300)
                    addProperty("uplinkOnly", 1)
                    addProperty("downlinkOnly", 1)
                })
            })
            add("system", JsonObject().apply {
                addProperty("statsOutboundUplink", true)
                addProperty("statsOutboundDownlink", true)
            })
        })

        // 4. Optional FakeDNS pool (strictly paired with "fakedns" DNS server & sniffing)
        if (settings.fakeDnsEnabled) {
            root.add("fakedns", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("ipPool", "198.18.0.0/15")
                    addProperty("poolSize", 65535)
                })
            })
        }

        // 5. DNS
        root.add("dns", buildDnsConfig(settings, hasGeoSite))

        // 6. Inbounds (Native Xray TUN inbound + local SOCKS5 & HTTP proxies)
        root.add("inbounds", buildInbounds(settings))

        // 7. Direct, Block & DNS-Out outbounds
        outbounds.add(JsonObject().apply {
            addProperty("tag", "direct")
            addProperty("protocol", "freedom")
            add("settings", JsonObject().apply {
                addProperty("domainStrategy", "UseIP")
            })
        })

        outbounds.add(JsonObject().apply {
            addProperty("tag", "block")
            addProperty("protocol", "blackhole")
            add("settings", JsonObject().apply {
                add("response", JsonObject().apply {
                    addProperty("type", "http")
                })
            })
        })

        outbounds.add(JsonObject().apply {
            addProperty("tag", "dns-out")
            addProperty("protocol", "dns")
        })

        root.add("outbounds", outbounds)

        // 8. Routing
        root.add("routing", buildRoutingConfig(settings, hasGeoIp, hasGeoSite))

        return gson.toJson(root)
    }

    private fun buildDnsConfig(settings: UserSettings, hasGeoSite: Boolean): JsonObject {
        val servers = JsonArray()
        if (settings.fakeDnsEnabled) {
            servers.add("fakedns")
        }
        // DoH over TCP works through proxy even when remote server does not relay UDP,
        // with plain 1.1.1.1 & 8.8.8.8 as fast standard resolvers.
        servers.add("https://1.1.1.1/dns-query")
        servers.add("1.1.1.1")
        servers.add("8.8.8.8")

        if (settings.iranDirectEnabled) {
            servers.add(JsonObject().apply {
                addProperty("address", IRAN_DIRECT_DNS)
                addProperty("skipFallback", true)
                add("domains", JsonArray().apply {
                    if (hasGeoSite) add("geosite:ir")
                    add("domain:ir")
                })
            })
        }

        return JsonObject().apply {
            addProperty("tag", "dns-module")
            add("servers", servers)
            addProperty("queryStrategy", "UseIPv4")
        }
    }

    private fun buildInbounds(settings: UserSettings): JsonArray {
        val listenAddress = if (settings.allowLanShare) "0.0.0.0" else "127.0.0.1"
        val destOverride = JsonArray().apply {
            add("http")
            add("tls")
            add("quic")
            if (settings.fakeDnsEnabled) add("fakedns")
        }

        fun makeSniffing(): JsonObject = JsonObject().apply {
            addProperty("enabled", true)
            add("destOverride", destOverride.deepCopy())
            addProperty("routeOnly", false)
        }

        // Native Xray TUN inbound consumes xray.tun.fd passed via CoreController.startLoop(json, tunFd)
        val tunInbound = JsonObject().apply {
            addProperty("tag", "tun")
            addProperty("port", 0)
            addProperty("protocol", "tun")
            add("settings", JsonObject().apply {
                addProperty("name", "xray0")
                addProperty("MTU", AppConfig.TUN_MTU)
                addProperty("userLevel", 8)
            })
            add("sniffing", makeSniffing())
        }

        val socksInbound = JsonObject().apply {
            addProperty("tag", "socks-in")
            addProperty("port", AppConfig.LOCAL_SOCKS_PORT)
            addProperty("listen", listenAddress)
            addProperty("protocol", "socks")
            add("settings", JsonObject().apply {
                addProperty("auth", "noauth")
                addProperty("udp", true)
                addProperty("userLevel", 8)
            })
            add("sniffing", makeSniffing())
        }

        val httpInbound = JsonObject().apply {
            addProperty("tag", "http-in")
            addProperty("port", AppConfig.LOCAL_HTTP_PORT)
            addProperty("listen", listenAddress)
            addProperty("protocol", "http")
            add("settings", JsonObject().apply {
                addProperty("userLevel", 8)
            })
            add("sniffing", makeSniffing())
        }

        return JsonArray().apply {
            add(tunInbound)
            add(socksInbound)
            add(httpInbound)
        }
    }

    private fun buildFragmentOutbound(settings: UserSettings): JsonObject {
        return JsonObject().apply {
            addProperty("tag", "fragment")
            addProperty("protocol", "freedom")
            add("settings", JsonObject().apply {
                add("fragment", JsonObject().apply {
                    addProperty("packets", settings.fragmentPackets.ifBlank { "tlshello" })
                    addProperty("length", settings.fragmentLength.ifBlank { "10-20" })
                    addProperty("interval", settings.fragmentInterval.ifBlank { "10-20" })
                })
            })
            // Note: Do NOT set "mark" (SO_MARK requires CAP_NET_ADMIN/root on Android and fails with EPERM).
            add("streamSettings", JsonObject().apply {
                add("sockopt", JsonObject().apply {
                    addProperty("tcpNoDelay", true)
                })
            })
        }
    }

    private fun buildRoutingConfig(
        settings: UserSettings,
        hasGeoIp: Boolean,
        hasGeoSite: Boolean
    ): JsonObject {
        val rules = JsonArray()

        // 1. Intercept all TUN port-53 DNS queries into Xray's built-in DNS engine (supports FakeDNS & Iran DNS)
        rules.add(JsonObject().apply {
            addProperty("type", "field")
            add("inboundTag", JsonArray().apply { add("tun") })
            addProperty("port", 53)
            addProperty("outboundTag", "dns-out")
        })

        // 2. Route Xray's own Iran DNS queries direct, and remote DNS queries through proxy (blocks ISP DNS hijack)
        if (settings.iranDirectEnabled) {
            rules.add(JsonObject().apply {
                addProperty("type", "field")
                add("inboundTag", JsonArray().apply { add("dns-module") })
                add("ip", JsonArray().apply { add(IRAN_DIRECT_DNS) })
                addProperty("outboundTag", "direct")
            })
        }
        rules.add(JsonObject().apply {
            addProperty("type", "field")
            add("inboundTag", JsonArray().apply { add("dns-module") })
            addProperty("outboundTag", "proxy")
        })

        // 3. Bypass LAN / Private IPs
        if (settings.bypassLanEnabled) {
            rules.add(JsonObject().apply {
                addProperty("type", "field")
                add("ip", JsonArray().apply {
                    if (hasGeoIp) {
                        add("geoip:private")
                    } else {
                        privateIpCidrs.forEach { add(it) }
                    }
                })
                addProperty("outboundTag", "direct")
            })
        }

        // 4. Direct Domestic Traffic (Iran)
        if (settings.iranDirectEnabled) {
            rules.add(JsonObject().apply {
                addProperty("type", "field")
                add("domain", JsonArray().apply {
                    if (hasGeoSite) add("geosite:ir")
                    builtinIranDomains.forEach { add(it) }
                })
                addProperty("outboundTag", "direct")
            })

            if (hasGeoIp) {
                rules.add(JsonObject().apply {
                    addProperty("type", "field")
                    add("ip", JsonArray().apply { add("geoip:ir") })
                    addProperty("outboundTag", "direct")
                })
            }
        }

        // 5. Catch-all TCP & UDP traffic -> proxy (valid Xray schema; never uses invalid port 0)
        rules.add(JsonObject().apply {
            addProperty("type", "field")
            addProperty("network", "tcp,udp")
            addProperty("outboundTag", "proxy")
        })

        return JsonObject().apply {
            addProperty("domainStrategy", "IPIfNonMatch")
            add("rules", rules)
        }
    }

    private fun buildProxyOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JsonObject? {
        return when (node.protocol) {
            ProtocolType.VLESS -> buildVlessOutbound(node, settings, useFragment)
            ProtocolType.VMESS -> buildVmessOutbound(node, settings, useFragment)
            ProtocolType.TROJAN -> buildTrojanOutbound(node, settings, useFragment)
            ProtocolType.SHADOWSOCKS -> buildShadowsocksOutbound(node, settings)
            ProtocolType.UNKNOWN -> null
        }
    }

    private fun buildVlessOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JsonObject? {
        val uri = ConfigLinkParser.parseProxyUri(node.rawUri) ?: return null
        val uuid = uri.userInfo.trim()
        if (uuid.isBlank()) return null

        val encryption = uri.getQueryParameter("encryption")?.ifBlank { "none" } ?: "none"
        val flow = uri.getQueryParameter("flow").orEmpty().trim()

        val user = JsonObject().apply {
            addProperty("id", uuid)
            addProperty("encryption", encryption)
            if (flow.isNotBlank()) addProperty("flow", flow)
            addProperty("level", 8)
        }

        val vnext = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("address", node.address)
                addProperty("port", node.port)
                add("users", JsonArray().apply { add(user) })
            })
        }

        val streamSettings = buildStreamSettingsFromUri(uri, node.address, useFragment, defaultSecurity = "none")
        val security = streamSettings.get("security")?.asString.orEmpty()

        return JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "vless")
            add("settings", JsonObject().apply { add("vnext", vnext) })
            add("streamSettings", streamSettings)
            // XTLS Vision / Reality do not combine with Mux
            if (settings.muxEnabled && flow.isBlank() && security != "reality") {
                add("mux", buildMuxObject())
            }
        }
    }

    private fun buildTrojanOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JsonObject? {
        val uri = ConfigLinkParser.parseProxyUri(node.rawUri) ?: return null
        val password = uri.userInfo.trim()
        if (password.isBlank()) return null

        val servers = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("address", node.address)
                addProperty("port", node.port)
                addProperty("password", password)
                addProperty("level", 8)
            })
        }

        val streamSettings = buildStreamSettingsFromUri(uri, node.address, useFragment, defaultSecurity = "tls")
        val security = streamSettings.get("security")?.asString.orEmpty()

        return JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "trojan")
            add("settings", JsonObject().apply { add("servers", servers) })
            add("streamSettings", streamSettings)
            if (settings.muxEnabled && security != "reality") {
                add("mux", buildMuxObject())
            }
        }
    }

    private fun buildVmessOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JsonObject? {
        val encoded = node.rawUri.substringAfter("vmess://").substringBefore("#").trim()
        val jsonText = ConfigLinkParser.safeBase64Decode(encoded) ?: return null
        val parsedEl = JsonParser.parseString(ConfigLinkParser.stripBom(jsonText))
        if (!parsedEl.isJsonObject) return null
        val obj = parsedEl.asJsonObject

        val uuid = obj.optString("id").trim()
        if (uuid.isBlank()) return null
        val alterId = obj.optInt("aid") ?: 0
        val security = obj.optString("scy").ifBlank { "auto" }
        val net = obj.optString("net").lowercase().ifBlank { "tcp" }
        val type = obj.optString("type").lowercase()
        val hostHeader = obj.optString("host").trim()
        val path = obj.optString("path").trim()
        val tls = obj.optString("tls").lowercase().trim()
        val sni = obj.optString("sni").ifBlank { hostHeader }.ifBlank { node.address }
        val fp = obj.optString("fp").ifBlank { "chrome" }
        val alpn = obj.optString("alpn").trim()
        val allowInsecureRaw = obj.optString("allowInsecure").ifBlank { obj.optString("skip-cert-verify") }
        val allowInsecure = allowInsecureRaw == "1" || allowInsecureRaw.equals("true", ignoreCase = true)

        val user = JsonObject().apply {
            addProperty("id", uuid)
            addProperty("alterId", alterId)
            addProperty("security", security)
            addProperty("level", 8)
        }

        val vnext = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("address", node.address)
                addProperty("port", node.port)
                add("users", JsonArray().apply { add(user) })
            })
        }

        val streamSettings = buildStreamSettings(
            network = net,
            security = if (tls == "tls") "tls" else "none",
            sni = sni,
            hostHeader = hostHeader,
            path = path,
            headerType = type,
            serviceName = path,
            grpcAuthority = hostHeader,
            grpcMultiMode = type == "multi",
            fingerprint = fp,
            alpn = alpn,
            allowInsecure = allowInsecure,
            realityPbk = "",
            realitySid = "",
            realitySpx = "",
            xhttpMode = "auto",
            useFragment = useFragment
        )

        return JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "vmess")
            add("settings", JsonObject().apply { add("vnext", vnext) })
            add("streamSettings", streamSettings)
            if (settings.muxEnabled) {
                add("mux", buildMuxObject())
            }
        }
    }

    private fun buildShadowsocksOutbound(
        node: ServerNodeEntity,
        settings: UserSettings
    ): JsonObject? {
        val withoutScheme = node.rawUri.substringAfter("ss://").substringBefore("#").substringBefore("?").trim()
        val decodedAuth = if (withoutScheme.contains("@")) {
            val rawUserInfo = ConfigLinkParser.decodePercent(withoutScheme.substringBeforeLast("@"), plusAsSpace = false)
            if (rawUserInfo.contains(":")) rawUserInfo else ConfigLinkParser.safeBase64Decode(rawUserInfo)
        } else {
            ConfigLinkParser.safeBase64Decode(withoutScheme)?.substringBeforeLast("@")
        } ?: return null

        val colonIdx = decodedAuth.indexOf(':')
        if (colonIdx <= 0) return null
        val method = decodedAuth.substring(0, colonIdx).trim()
        val password = decodedAuth.substring(colonIdx + 1)
        if (method.isBlank()) return null

        val servers = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("address", node.address)
                addProperty("port", node.port)
                addProperty("method", method)
                addProperty("password", password)
                addProperty("level", 8)
            })
        }

        return JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "shadowsocks")
            add("settings", JsonObject().apply { add("servers", servers) })
            if (settings.muxEnabled) {
                add("mux", buildMuxObject())
            }
        }
    }

    private fun buildStreamSettingsFromUri(
        uri: ParsedProxyUri,
        fallbackHost: String,
        useFragment: Boolean,
        defaultSecurity: String = "none"
    ): JsonObject {
        val network = uri.getQueryParameter("type")?.lowercase()?.ifBlank { "tcp" } ?: "tcp"
        val security = uri.getQueryParameter("security")?.lowercase()?.ifBlank { defaultSecurity } ?: defaultSecurity
        val sni = uri.getQueryParameter("sni")?.takeIf { it.isNotBlank() }
            ?: uri.getQueryParameter("peer")?.takeIf { it.isNotBlank() }
            ?: uri.getQueryParameter("host")?.takeIf { it.isNotBlank() }
            ?: fallbackHost
        val hostHeader = uri.getQueryParameter("host").orEmpty().trim()
        val path = uri.getQueryParameter("path").orEmpty().trim()
        val headerType = uri.getQueryParameter("headerType").orEmpty().trim()
        val serviceName = uri.getQueryParameter("serviceName")?.takeIf { it.isNotBlank() } ?: path
        val authority = uri.getQueryParameter("authority").orEmpty().trim()
        val mode = uri.getQueryParameter("mode")?.lowercase()?.ifBlank { "auto" } ?: "auto"
        val fp = uri.getQueryParameter("fp")?.ifBlank { "chrome" } ?: "chrome"
        val alpn = uri.getQueryParameter("alpn").orEmpty().trim()
        val allowInsecureParam = uri.getQueryParameter("allowInsecure")
            ?: uri.getQueryParameter("insecure")
            ?: ""
        val allowInsecure = allowInsecureParam == "1" || allowInsecureParam.equals("true", ignoreCase = true)
        val pbk = uri.getQueryParameter("pbk").orEmpty().trim()
        val sid = uri.getQueryParameter("sid").orEmpty().trim()
        val spx = uri.getQueryParameter("spx").orEmpty().trim()

        return buildStreamSettings(
            network = network,
            security = security,
            sni = sni,
            hostHeader = hostHeader,
            path = path,
            headerType = headerType,
            serviceName = serviceName,
            grpcAuthority = authority,
            grpcMultiMode = mode == "multi",
            fingerprint = fp,
            alpn = alpn,
            allowInsecure = allowInsecure,
            realityPbk = pbk,
            realitySid = sid,
            realitySpx = spx,
            xhttpMode = mode,
            useFragment = useFragment
        )
    }

    private fun buildStreamSettings(
        network: String,
        security: String,
        sni: String,
        hostHeader: String,
        path: String,
        headerType: String,
        serviceName: String,
        grpcAuthority: String,
        grpcMultiMode: Boolean,
        fingerprint: String,
        alpn: String,
        allowInsecure: Boolean,
        realityPbk: String,
        realitySid: String,
        realitySpx: String,
        xhttpMode: String,
        useFragment: Boolean
    ): JsonObject {
        val normalizedNet = when (network) {
            "websocket" -> "ws"
            "splithttp" -> "xhttp"
            "raw" -> "tcp"
            else -> network
        }

        val stream = JsonObject().apply {
            addProperty("network", normalizedNet)
            addProperty("security", security)
        }

        when (security) {
            "tls" -> {
                stream.add("tlsSettings", JsonObject().apply {
                    addProperty("serverName", sni)
                    addProperty("allowInsecure", allowInsecure)
                    addProperty("fingerprint", fingerprint)
                    if (alpn.isNotBlank()) {
                        add("alpn", JsonArray().apply {
                            alpn.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { add(it) }
                        })
                    }
                })
            }
            "reality" -> {
                stream.add("realitySettings", JsonObject().apply {
                    addProperty("serverName", sni)
                    addProperty("fingerprint", fingerprint)
                    addProperty("publicKey", realityPbk)
                    addProperty("shortId", realitySid)
                    if (realitySpx.isNotBlank()) addProperty("spiderX", realitySpx)
                })
            }
        }

        when (normalizedNet) {
            "ws" -> {
                stream.add("wsSettings", JsonObject().apply {
                    addProperty("path", path.ifBlank { "/" })
                    if (hostHeader.isNotBlank()) {
                        addProperty("host", hostHeader)
                    }
                })
            }
            "grpc" -> {
                stream.add("grpcSettings", JsonObject().apply {
                    addProperty("serviceName", serviceName)
                    if (grpcAuthority.isNotBlank()) addProperty("authority", grpcAuthority)
                    addProperty("multiMode", grpcMultiMode)
                })
            }
            "httpupgrade" -> {
                stream.add("httpupgradeSettings", JsonObject().apply {
                    addProperty("path", path.ifBlank { "/" })
                    if (hostHeader.isNotBlank()) addProperty("host", hostHeader)
                })
            }
            "xhttp" -> {
                stream.add("xhttpSettings", JsonObject().apply {
                    addProperty("path", path.ifBlank { "/" })
                    addProperty("mode", xhttpMode)
                    if (hostHeader.isNotBlank()) addProperty("host", hostHeader)
                })
            }
            "tcp" -> {
                if (headerType.equals("http", ignoreCase = true)) {
                    stream.add("tcpSettings", JsonObject().apply {
                        add("header", JsonObject().apply {
                            addProperty("type", "http")
                            add("request", JsonObject().apply {
                                add("path", JsonArray().apply { add(path.ifBlank { "/" }) })
                                if (hostHeader.isNotBlank()) {
                                    add("headers", JsonObject().apply {
                                        add("Host", JsonArray().apply { add(hostHeader) })
                                    })
                                }
                            })
                        })
                    })
                }
            }
        }

        if (useFragment && (security == "tls" || security == "reality")) {
            stream.add("sockopt", JsonObject().apply {
                addProperty("dialerProxy", "fragment")
                addProperty("tcpKeepAliveIdle", 100)
                addProperty("tcpNoDelay", true)
            })
        }

        return stream
    }

    private fun buildMuxObject(): JsonObject {
        return JsonObject().apply {
            addProperty("enabled", true)
            addProperty("concurrency", 8)
            addProperty("xudpConcurrency", 8)
        }
    }
}
