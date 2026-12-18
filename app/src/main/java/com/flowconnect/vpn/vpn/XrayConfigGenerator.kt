package com.flowconnect.vpn.vpn

import android.content.Context
import android.net.Uri
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ProtocolType
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.updater.ConfigLinkParser
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

object XrayConfigGenerator {

    private val gson = GsonBuilder().disableHtmlEscaping().create()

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
     * Generates a complete Xray configuration JSON for the given [node] and [settings].
     * When [forDelayTestOnly] is true, builds a lightweight config with a single proxy outbound
     * suitable for Libv2ray.measureOutboundDelay().
     */
    fun generate(
        context: Context,
        node: ServerNodeEntity,
        settings: UserSettings,
        forDelayTestOnly: Boolean = false
    ): String {
        val root = JsonObject()

        // 1. Log
        root.add("log", JsonObject().apply {
            addProperty("loglevel", if (settings.proModeEnabled) "warning" else "error")
        })

        // 2. Stats & Policy (used for live traffic counters)
        if (!forDelayTestOnly) {
            root.add("stats", JsonObject())
            root.add("policy", JsonObject().apply {
                add("system", JsonObject().apply {
                    addProperty("statsOutboundUplink", true)
                    addProperty("statsOutboundDownlink", true)
                })
            })
        }

        // 3. DNS
        root.add("dns", buildDnsConfig(settings))

        // 4. Inbounds (SOCKS + HTTP local proxies)
        if (!forDelayTestOnly) {
            root.add("inbounds", buildInbounds(settings))
        }

        // 5. Outbounds (proxy + optional fragment dialer + direct + block)
        val outbounds = JsonArray()
        val useFragment = settings.fragmentEnabled && !forDelayTestOnly
        val proxyOutbound = buildProxyOutbound(node, settings, useFragment)
            ?: throw IllegalArgumentException("Unsupported or malformed server URI: ${node.protocol}")
        outbounds.add(proxyOutbound)

        if (useFragment) {
            outbounds.add(buildFragmentOutbound(settings))
        }

        outbounds.add(JsonObject().apply {
            addProperty("tag", "direct")
            addProperty("protocol", "freedom")
            add("settings", JsonObject().apply {
                addProperty("domainStrategy", "UseIPv4")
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

        root.add("outbounds", outbounds)

        // 6. Routing
        if (!forDelayTestOnly) {
            root.add("routing", buildRoutingConfig(context, settings))
        }

        return gson.toJson(root)
    }

    private fun buildDnsConfig(settings: UserSettings): JsonObject {
        val servers = JsonArray()
        if (settings.fakeDnsEnabled) {
            servers.add("fakedns")
        }
        servers.add("https://1.1.1.1/dns-query")
        servers.add("8.8.8.8")
        if (settings.iranDirectEnabled) {
            servers.add(JsonObject().apply {
                addProperty("address", "178.22.122.100")
                add("domains", JsonArray().apply { add("domain:ir") })
            })
        }

        return JsonObject().apply {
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
        val sniffing = JsonObject().apply {
            addProperty("enabled", true)
            add("destOverride", destOverride)
            addProperty("routeOnly", false)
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
            add("sniffing", sniffing)
        }

        val httpInbound = JsonObject().apply {
            addProperty("tag", "http-in")
            addProperty("port", AppConfig.LOCAL_HTTP_PORT)
            addProperty("listen", listenAddress)
            addProperty("protocol", "http")
            add("settings", JsonObject().apply {
                addProperty("userLevel", 8)
            })
            add("sniffing", sniffing)
        }

        return JsonArray().apply {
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
            add("streamSettings", JsonObject().apply {
                add("sockopt", JsonObject().apply {
                    addProperty("tcpNoDelay", true)
                    addProperty("mark", 255)
                })
            })
        }
    }

    private fun buildRoutingConfig(context: Context, settings: UserSettings): JsonObject {
        val rules = JsonArray()
        val hasGeoIp = GeoAssetManager.hasGeoIp(context)
        val hasGeoSite = GeoAssetManager.hasGeoSite(context)

        // Bypass LAN / Private IPs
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

        // Direct Domestic Traffic (Iran)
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

        // Default catch-all to proxy
        rules.add(JsonObject().apply {
            addProperty("type", "field")
            addProperty("port", "0-65535")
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
    ): JsonObject {
        val uri = Uri.parse(node.rawUri)
        val uuid = uri.userInfo?.trim().orEmpty()
        val encryption = uri.getQueryParameter("encryption")?.ifBlank { "none" } ?: "none"
        val flow = uri.getQueryParameter("flow").orEmpty()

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

        val streamSettings = buildStreamSettingsFromUri(uri, node.address, useFragment)

        return JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "vless")
            add("settings", JsonObject().apply { add("vnext", vnext) })
            add("streamSettings", streamSettings)
            if (settings.muxEnabled && flow.isBlank()) {
                add("mux", buildMuxObject())
            }
        }
    }

    private fun buildTrojanOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JsonObject {
        val uri = Uri.parse(node.rawUri)
        val password = uri.userInfo?.trim().orEmpty()

        val servers = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("address", node.address)
                addProperty("port", node.port)
                addProperty("password", password)
                addProperty("level", 8)
            })
        }

        val streamSettings = buildStreamSettingsFromUri(uri, node.address, useFragment, defaultSecurity = "tls")

        return JsonObject().apply {
            addProperty("tag", "proxy")
            addProperty("protocol", "trojan")
            add("settings", JsonObject().apply { add("servers", servers) })
            add("streamSettings", streamSettings)
            if (settings.muxEnabled) {
                add("mux", buildMuxObject())
            }
        }
    }

    private fun buildVmessOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JsonObject? {
        val encoded = node.rawUri.substringAfter("vmess://").trim()
        val jsonText = ConfigLinkParser.safeBase64Decode(encoded) ?: return null
        val obj = JsonParser.parseString(jsonText).asJsonObject

        val uuid = obj.get("id")?.asString?.trim().orEmpty()
        val alterId = obj.get("aid")?.asString?.toIntOrNull() ?: 0
        val security = obj.get("scy")?.asString?.ifBlank { "auto" } ?: "auto"
        val net = obj.get("net")?.asString?.lowercase()?.ifBlank { "tcp" } ?: "tcp"
        val type = obj.get("type")?.asString?.lowercase().orEmpty()
        val hostHeader = obj.get("host")?.asString.orEmpty()
        val path = obj.get("path")?.asString.orEmpty()
        val tls = obj.get("tls")?.asString?.lowercase().orEmpty()
        val sni = obj.get("sni")?.asString?.ifBlank { hostHeader } ?: node.address
        val fp = obj.get("fp")?.asString?.ifBlank { "chrome" } ?: "chrome"
        val alpn = obj.get("alpn")?.asString.orEmpty()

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
            sni = sni.ifBlank { node.address },
            hostHeader = hostHeader,
            path = path,
            headerType = type,
            serviceName = path,
            fingerprint = fp,
            alpn = alpn,
            allowInsecure = true,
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
        val withoutScheme = node.rawUri.substringAfter("ss://").substringBefore("#").substringBefore("?")
        val decodedAuth = if (withoutScheme.contains("@")) {
            val rawUserInfo = withoutScheme.substringBefore("@")
            if (rawUserInfo.contains(":")) rawUserInfo else ConfigLinkParser.safeBase64Decode(rawUserInfo)
        } else {
            ConfigLinkParser.safeBase64Decode(withoutScheme)?.substringBefore("@")
        } ?: return null

        val method = decodedAuth.substringBefore(":").trim()
        val password = decodedAuth.substringAfter(":", "").trim()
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
        uri: Uri,
        fallbackHost: String,
        useFragment: Boolean,
        defaultSecurity: String = "none"
    ): JsonObject {
        val network = uri.getQueryParameter("type")?.lowercase()?.ifBlank { "tcp" } ?: "tcp"
        val security = uri.getQueryParameter("security")?.lowercase()?.ifBlank { defaultSecurity } ?: defaultSecurity
        val sni = uri.getQueryParameter("sni")
            ?: uri.getQueryParameter("peer")
            ?: uri.getQueryParameter("host")
            ?: fallbackHost
        val hostHeader = uri.getQueryParameter("host").orEmpty()
        val path = uri.getQueryParameter("path").orEmpty()
        val headerType = uri.getQueryParameter("headerType").orEmpty()
        val serviceName = uri.getQueryParameter("serviceName") ?: path
        val fp = uri.getQueryParameter("fp")?.ifBlank { "chrome" } ?: "chrome"
        val alpn = uri.getQueryParameter("alpn").orEmpty()
        val allowInsecure = uri.getQueryParameter("allowInsecure") == "1" ||
            uri.getQueryParameter("allowInsecure").equals("true", ignoreCase = true)
        val pbk = uri.getQueryParameter("pbk").orEmpty()
        val sid = uri.getQueryParameter("sid").orEmpty()
        val spx = uri.getQueryParameter("spx").orEmpty()
        val mode = uri.getQueryParameter("mode")?.ifBlank { "auto" } ?: "auto"

        return buildStreamSettings(
            network = network,
            security = security,
            sni = sni,
            hostHeader = hostHeader,
            path = path,
            headerType = headerType,
            serviceName = serviceName,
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
                        add("headers", JsonObject().apply {
                            addProperty("Host", hostHeader)
                        })
                    }
                })
            }
            "grpc" -> {
                stream.add("grpcSettings", JsonObject().apply {
                    addProperty("serviceName", serviceName)
                    addProperty("multiMode", true)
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
