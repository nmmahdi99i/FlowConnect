package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.core.AppConfig
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ProtocolType
import com.flowconnect.vpn.data.preferences.UserSettings
import com.flowconnect.vpn.updater.ConfigLinkParser
import com.flowconnect.vpn.updater.ParsedProxyUri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Generates Xray-core v26.12+ compliant JSON configurations using org.json directly
 * (zero reflection / zero Gson model serialization -> 100% immune to R8 minification).
 *
 * Strictly conforms to Xray-core v26.12.22 schema:
 * - Flat outbound `settings` (legacy `vnext` and `servers` were removed in Xray PR #7505).
 * - Never emits removed `"allowInsecure": true` in `tlsSettings`; supports `pcs` & `vcn`.
 * - Normalizes REALITY `publicKey` (RawURLEncoding Base64), `shortId` (even hex <= 16),
 *   `spiderX` (leading `/`), and validates `fingerprint` against Xray's uTLS whitelist.
 * - Emits VLESS `flow` ONLY for `xtls-rprx-vision` / `xtls-rprx-vision-udp443` on `tcp`+`tls`/`reality`.
 * - Uses modern `settings.multiplex` (`maxInnerConns`) instead of legacy top-level `mux`.
 * - Uses modern `freedom` `sockopt.domainStrategy` & `firewall` block rule (zero deprecation warnings).
 */
object XrayConfigGenerator {

    private const val IRAN_DIRECT_DNS = "178.22.122.100"

    private val VALID_UTLS_FINGERPRINTS = setOf(
        "chrome",
        "firefox",
        "safari",
        "ios",
        "android",
        "edge",
        "360",
        "qq",
        "random",
        "randomized",
        "randomizednoalpn"
    )

    private val VALID_VLESS_FLOWS = setOf(
        "xtls-rprx-vision",
        "xtls-rprx-vision-udp443"
    )

    private val VALID_XHTTP_MODES = setOf(
        "auto",
        "packet-up",
        "stream-up",
        "stream-one"
    )

    private val VALID_VMESS_SECURITIES = setOf(
        "auto",
        "aes-128-gcm",
        "chacha20-poly1305",
        "none",
        "zero"
    )

    private val VALID_SHADOWSOCKS_CIPHERS = setOf(
        "aes-128-gcm",
        "aead_aes_128_gcm",
        "aes-256-gcm",
        "aead_aes_256_gcm",
        "chacha20-poly1305",
        "aead_chacha20_poly1305",
        "chacha20-ietf-poly1305",
        "xchacha20-poly1305",
        "aead_xchacha20_poly1305",
        "xchacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm",
        "2022-blake3-aes-256-gcm",
        "2022-blake3-chacha20-poly1305"
    )

    private val DUMMY_REMARK_HINTS = listOf(
        "gb left",
        "mb left",
        "tb left",
        "expire",
        "expired",
        "traffic",
        "remaining",
        "reset",
        "باقی",
        "حجم",
        "انقضا",
        "ترافیک",
        "اطلاع"
    )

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
     * Detects dummy subscription info nodes (e.g., "28102-88.44GB Left" pointing to 127.0.0.1 / 0.0.0.0
     * or invalid ports/hosts) so Auto-Fastest and ping sweeps skip them cleanly.
     */
    fun isDummyInfoNode(node: ServerNodeEntity): Boolean {
        val host = node.address.trim().lowercase()
        if (host.isBlank() || node.port !in 1..65535) return true
        if (isLoopbackOrUnspecifiedHost(host)) return true

        val lowerName = node.name.lowercase()
        if (DUMMY_REMARK_HINTS.any { lowerName.contains(it) }) {
            // Confirm it also looks synthetic (e.g. non-standard UUID, port 1/80/443 on private/test host, or unbuildable)
            if (isPrivateOrLocalAddress(host) || host == "example.com" || host.endsWith(".invalid")) {
                return true
            }
            if (node.protocol == ProtocolType.VLESS) {
                val uri = ConfigLinkParser.parseProxyUri(node.rawUri) ?: return true
                val uid = uri.userInfo.trim()
                if (uid.length < 8 || uid.all { it == '0' || it == '-' }) return true
                val sec = uri.getQueryParameter("security")?.lowercase().orEmpty()
                val enc = uri.getQueryParameter("encryption")?.lowercase().orEmpty()
                if ((sec.isBlank() || sec == "none") && (enc.isBlank() || enc == "none")) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Returns true iff [node] is NOT a dummy info node AND produces a valid Xray v26.12+ outbound
     * (also rejecting plaintext VLESS/Trojan on public addresses which Xray v26.12 prohibits).
     */
    fun isUsableProxyNode(node: ServerNodeEntity): Boolean {
        if (isDummyInfoNode(node)) return false
        val outbound = buildProxyOutbound(node, UserSettings(), useFragment = false) ?: return false

        val protocol = outbound.optString("protocol")
        val settings = outbound.optJSONObject("settings") ?: return false
        val stream = outbound.optJSONObject("streamSettings")
        val security = stream?.optString("security").orEmpty()

        if ((protocol == "vless" || protocol == "trojan") && (security.isBlank() || security == "none")) {
            val enc = settings.optString("encryption")
            val hasVlessEnc = protocol == "vless" && enc.isNotBlank() && enc != "none"
            if (!hasVlessEnc && !isPrivateOrLocalAddress(node.address)) {
                return false
            }
        }
        return true
    }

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
     * Pure JVM-testable Xray JSON generator conforming strictly to Xray-core v26.12+ schema.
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
        val root = JSONObject()

        // 1. Log
        root.put("log", JSONObject().apply {
            put("loglevel", if (!forDelayTestOnly && settings.proModeEnabled) "warning" else "error")
        })

        // 2. Outbounds ("proxy" FIRST so it is Xray's default outbound)
        val outbounds = JSONArray()
        val useFragment = settings.fragmentEnabled
        val proxyOutbound = buildProxyOutbound(node, settings, useFragment)
            ?: throw IllegalArgumentException("Unsupported or malformed server URI: ${node.protocol}")
        outbounds.put(proxyOutbound)

        val proxyUsesFragment = proxyOutbound
            .optJSONObject("streamSettings")
            ?.optJSONObject("sockopt")
            ?.optString("dialerProxy") == "fragment"

        if (proxyUsesFragment) {
            outbounds.put(buildFragmentOutbound(settings))
        }

        if (forDelayTestOnly) {
            root.put("outbounds", outbounds)
            return root.toString()
        }

        // 3. Stats & Policy (live traffic counters + v2rayNG-aligned timeouts)
        root.put("stats", JSONObject())
        root.put("policy", JSONObject().apply {
            put("levels", JSONObject().apply {
                put("8", JSONObject().apply {
                    put("handshake", 4)
                    put("connIdle", 300)
                    put("uplinkOnly", 1)
                    put("downlinkOnly", 1)
                })
            })
            put("system", JSONObject().apply {
                put("statsOutboundUplink", true)
                put("statsOutboundDownlink", true)
            })
        })

        // 4. Optional FakeDNS pool (strictly paired with "fakedns" DNS server & sniffing)
        if (settings.fakeDnsEnabled) {
            root.put("fakedns", JSONArray().apply {
                put(JSONObject().apply {
                    put("ipPool", "198.18.0.0/15")
                    put("poolSize", 65535)
                })
            })
        }

        // 5. DNS
        root.put("dns", buildDnsConfig(settings, hasGeoSite))

        // 6. Inbounds (Native Xray TUN inbound + local SOCKS5 & HTTP proxies)
        root.put("inbounds", buildInbounds(settings))

        // 7. Direct, Block & DNS-Out outbounds (modern Xray v26.12 schema, zero deprecation warnings)
        outbounds.put(JSONObject().apply {
            put("tag", "direct")
            put("protocol", "freedom")
            put("settings", JSONObject())
            put("streamSettings", JSONObject().apply {
                put("sockopt", JSONObject().apply {
                    put("domainStrategy", "UseIP")
                })
            })
        })

        outbounds.put(JSONObject().apply {
            put("tag", "block")
            put("protocol", "freedom")
            put("settings", JSONObject().apply {
                put("firewall", JSONArray().apply {
                    put(JSONObject().apply {
                        put("action", "block")
                        put("reply", JSONObject().apply {
                            put("type", "http")
                        })
                    })
                })
            })
        })

        outbounds.put(JSONObject().apply {
            put("tag", "dns-out")
            put("protocol", "dns")
        })

        root.put("outbounds", outbounds)

        // 8. Routing
        root.put("routing", buildRoutingConfig(settings, hasGeoIp, hasGeoSite))

        return root.toString()
    }

    private fun buildDnsConfig(settings: UserSettings, hasGeoSite: Boolean): JSONObject {
        val servers = JSONArray()
        if (settings.fakeDnsEnabled) {
            servers.put("fakedns")
        }
        // DoH over TCP works through proxy even when remote server does not relay UDP,
        // with plain 1.1.1.1 & 8.8.8.8 as fast standard resolvers.
        servers.put("https://1.1.1.1/dns-query")
        servers.put("1.1.1.1")
        servers.put("8.8.8.8")

        if (settings.iranDirectEnabled) {
            servers.put(JSONObject().apply {
                put("address", IRAN_DIRECT_DNS)
                put("skipFallback", true)
                put("domains", JSONArray().apply {
                    if (hasGeoSite) put("geosite:ir")
                    put("domain:ir")
                })
            })
        }

        return JSONObject().apply {
            put("tag", "dns-module")
            put("servers", servers)
            put("queryStrategy", "UseIPv4")
        }
    }

    private fun buildInbounds(settings: UserSettings): JSONArray {
        val listenAddress = if (settings.allowLanShare) "0.0.0.0" else "127.0.0.1"

        fun makeSniffing(): JSONObject = JSONObject().apply {
            put("enabled", true)
            put("destOverride", JSONArray().apply {
                put("http")
                put("tls")
                put("quic")
                if (settings.fakeDnsEnabled) put("fakedns")
            })
            put("routeOnly", false)
        }

        // Native Xray TUN inbound consumes xray.tun.fd passed via CoreController.startLoop(json, tunFd)
        val tunInbound = JSONObject().apply {
            put("tag", "tun")
            put("port", 0)
            put("protocol", "tun")
            put("settings", JSONObject().apply {
                put("name", "xray0")
                put("MTU", AppConfig.TUN_MTU)
                put("userLevel", 8)
            })
            put("sniffing", makeSniffing())
        }

        val socksInbound = JSONObject().apply {
            put("tag", "socks-in")
            put("port", AppConfig.LOCAL_SOCKS_PORT)
            put("listen", listenAddress)
            put("protocol", "socks")
            put("settings", JSONObject().apply {
                put("auth", "noauth")
                put("udp", true)
                put("userLevel", 8)
            })
            put("sniffing", makeSniffing())
        }

        val httpInbound = JSONObject().apply {
            put("tag", "http-in")
            put("port", AppConfig.LOCAL_HTTP_PORT)
            put("listen", listenAddress)
            put("protocol", "http")
            put("settings", JSONObject().apply {
                put("userLevel", 8)
            })
            put("sniffing", makeSniffing())
        }

        return JSONArray().apply {
            put(tunInbound)
            put(socksInbound)
            put(httpInbound)
        }
    }

    private fun buildFragmentOutbound(settings: UserSettings): JSONObject {
        return JSONObject().apply {
            put("tag", "fragment")
            put("protocol", "freedom")
            put("settings", JSONObject().apply {
                put("fragment", JSONObject().apply {
                    put("packets", settings.fragmentPackets.ifBlank { "tlshello" })
                    put("length", settings.fragmentLength.ifBlank { "10-20" })
                    put("interval", settings.fragmentInterval.ifBlank { "10-20" })
                })
            })
            // Note: Do NOT set "mark" (SO_MARK requires CAP_NET_ADMIN/root on Android and fails with EPERM).
            put("streamSettings", JSONObject().apply {
                put("sockopt", JSONObject().apply {
                    put("tcpNoDelay", true)
                })
            })
        }
    }

    private fun buildRoutingConfig(
        settings: UserSettings,
        hasGeoIp: Boolean,
        hasGeoSite: Boolean
    ): JSONObject {
        val rules = JSONArray()

        // 1. Intercept all TUN port-53 DNS queries into Xray's built-in DNS engine (supports FakeDNS & Iran DNS)
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().apply { put("tun") })
            put("port", 53)
            put("outboundTag", "dns-out")
        })

        // 2. Route Xray's own Iran DNS queries direct, and remote DNS queries through proxy (blocks ISP DNS hijack)
        if (settings.iranDirectEnabled) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("inboundTag", JSONArray().apply { put("dns-module") })
                put("ip", JSONArray().apply { put(IRAN_DIRECT_DNS) })
                put("outboundTag", "direct")
            })
        }
        rules.put(JSONObject().apply {
            put("type", "field")
            put("inboundTag", JSONArray().apply { put("dns-module") })
            put("outboundTag", "proxy")
        })

        // 3. Bypass LAN / Private IPs
        if (settings.bypassLanEnabled) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("ip", JSONArray().apply {
                    if (hasGeoIp) {
                        put("geoip:private")
                    } else {
                        privateIpCidrs.forEach { put(it) }
                    }
                })
                put("outboundTag", "direct")
            })
        }

        // 4. Direct Domestic Traffic (Iran)
        if (settings.iranDirectEnabled) {
            rules.put(JSONObject().apply {
                put("type", "field")
                put("domain", JSONArray().apply {
                    if (hasGeoSite) put("geosite:ir")
                    builtinIranDomains.forEach { put(it) }
                })
                put("outboundTag", "direct")
            })

            if (hasGeoIp) {
                rules.put(JSONObject().apply {
                    put("type", "field")
                    put("ip", JSONArray().apply { put("geoip:ir") })
                    put("outboundTag", "direct")
                })
            }
        }

        // 5. Catch-all TCP & UDP traffic -> proxy (valid Xray schema; never uses invalid port 0)
        rules.put(JSONObject().apply {
            put("type", "field")
            put("network", "tcp,udp")
            put("outboundTag", "proxy")
        })

        return JSONObject().apply {
            put("domainStrategy", "IPIfNonMatch")
            put("rules", rules)
        }
    }

    private fun buildProxyOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JSONObject? {
        if (node.address.isBlank() || node.port !in 1..65535) return null
        return when (node.protocol) {
            ProtocolType.VLESS -> buildVlessOutbound(node, settings, useFragment)
            ProtocolType.VMESS -> buildVmessOutbound(node, settings, useFragment)
            ProtocolType.TROJAN -> buildTrojanOutbound(node, useFragment)
            ProtocolType.SHADOWSOCKS -> buildShadowsocksOutbound(node)
            ProtocolType.UNKNOWN -> null
        }
    }

    private fun buildVlessOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JSONObject? {
        val uri = ConfigLinkParser.parseProxyUri(node.rawUri) ?: return null
        val uuid = uri.userInfo.trim()
        if (uuid.isBlank()) return null

        val rawEncryption = uri.getQueryParameter("encryption").orEmpty().trim()
        val encryption = normalizeVlessEncryption(rawEncryption)

        val streamSettings = buildStreamSettingsFromUri(
            uri = uri,
            fallbackHost = node.address,
            useFragment = useFragment,
            defaultSecurity = "none"
        ) ?: return null

        val network = streamSettings.optString("network", "tcp")
        val security = streamSettings.optString("security", "none")

        // Emit flow ONLY when valid (xtls-rprx-vision[-udp443]) AND transport is tcp/raw AND security is tls/reality
        val rawFlow = uri.getQueryParameter("flow").orEmpty().trim()
        val effectiveFlow = if (
            rawFlow in VALID_VLESS_FLOWS &&
            network == "tcp" &&
            (security == "tls" || security == "reality")
        ) {
            rawFlow
        } else {
            ""
        }

        val outboundSettings = JSONObject().apply {
            put("address", node.address.trim())
            put("port", node.port)
            put("id", uuid)
            put("encryption", encryption)
            if (effectiveFlow.isNotEmpty()) {
                put("flow", effectiveFlow)
            }
            put("level", 8)
            // Xray v26.12+: Multiplex lives in settings.multiplex (never combine with Vision, Reality, or XHTTP)
            if (settings.muxEnabled && effectiveFlow.isEmpty() && security != "reality" && network != "xhttp") {
                put("multiplex", buildMultiplexObject())
            }
        }

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vless")
            put("settings", outboundSettings)
            put("streamSettings", streamSettings)
        }
    }

    private fun buildTrojanOutbound(
        node: ServerNodeEntity,
        useFragment: Boolean
    ): JSONObject? {
        val uri = ConfigLinkParser.parseProxyUri(node.rawUri) ?: return null
        val password = uri.userInfo
        if (password.isEmpty()) return null

        val streamSettings = buildStreamSettingsFromUri(
            uri = uri,
            fallbackHost = node.address,
            useFragment = useFragment,
            defaultSecurity = "tls"
        ) ?: return null

        val outboundSettings = JSONObject().apply {
            put("address", node.address.trim())
            put("port", node.port)
            put("password", password)
            put("level", 8)
        }

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "trojan")
            put("settings", outboundSettings)
            put("streamSettings", streamSettings)
        }
    }

    private fun buildVmessOutbound(
        node: ServerNodeEntity,
        settings: UserSettings,
        useFragment: Boolean
    ): JSONObject? {
        val encoded = node.rawUri.substringAfter("vmess://").substringBefore("#").trim()
        val jsonText = ConfigLinkParser.safeBase64Decode(encoded) ?: return null
        val obj = runCatching { JSONObject(ConfigLinkParser.stripBom(jsonText)) }.getOrNull() ?: return null

        val uuid = obj.optSafeString("id").trim()
        if (uuid.isBlank()) return null

        val rawScy = obj.optSafeString("scy").lowercase().trim()
        val vmessSecurity = if (rawScy in VALID_VMESS_SECURITIES) rawScy else "auto"

        val net = obj.optSafeString("net").lowercase().ifBlank { "tcp" }
        val type = obj.optSafeString("type").lowercase().trim()
        val hostHeader = obj.optSafeString("host").trim()
        val path = obj.optSafeString("path").trim()
        val tls = obj.optSafeString("tls").lowercase().trim()
        val sni = obj.optSafeString("sni").ifBlank { hostHeader }.ifBlank { node.address }
        val fp = obj.optSafeString("fp").trim()
        val alpn = obj.optSafeString("alpn").trim()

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
            pinnedPeerCertSha256 = "",
            verifyPeerCertByName = "",
            realityPbk = "",
            realitySid = "",
            realitySpx = "",
            realityPqv = "",
            xhttpMode = "auto",
            xhttpExtraJson = "",
            useFragment = useFragment
        ) ?: return null

        val normalizedNet = streamSettings.optString("network", "tcp")

        val outboundSettings = JSONObject().apply {
            put("address", node.address.trim())
            put("port", node.port)
            put("id", uuid)
            put("security", vmessSecurity)
            put("level", 8)
            if (settings.muxEnabled && normalizedNet != "xhttp") {
                put("multiplex", buildMultiplexObject())
            }
        }

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vmess")
            put("settings", outboundSettings)
            put("streamSettings", streamSettings)
        }
    }

    private fun buildShadowsocksOutbound(node: ServerNodeEntity): JSONObject? {
        val creds = parseShadowsocksCredentials(node.rawUri) ?: return null
        val (method, password) = creds
        if (method.isBlank() || password.isEmpty()) return null

        val normalizedMethod = normalizeShadowsocksMethod(method) ?: return null

        val outboundSettings = JSONObject().apply {
            put("address", node.address.trim())
            put("port", node.port)
            put("method", normalizedMethod)
            put("password", password)
            put("level", 8)
        }

        return JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "shadowsocks")
            put("settings", outboundSettings)
        }
    }

    /**
     * Parses Shadowsocks method & password from BOTH:
     * - SIP002: `ss://base64(method:password)@host:port#remark` or `ss://method:urlEncoded(password)@host:port#remark`
     * - Legacy full-Base64: `ss://base64(method:password@host:port)#remark`
     */
    internal fun parseShadowsocksCredentials(rawUri: String): Pair<String, String>? {
        val afterScheme = rawUri.substringAfter("ss://", missingDelimiterValue = "")
        if (afterScheme.isBlank()) return null

        val beforeHash = afterScheme.substringBefore("#")
        val mainPart = beforeHash.substringBefore("?").trim().removeSuffix("/")

        val decodedAuth = if (mainPart.contains("@")) {
            val rawUserInfo = mainPart.substringBeforeLast("@")
            val percentDecoded = ConfigLinkParser.decodePercent(rawUserInfo, plusAsSpace = false)
            if (percentDecoded.contains(":")) {
                // Plaintext SIP002: method:password (percent-decoded)
                percentDecoded
            } else {
                // Base64-encoded userinfo in SIP002 (try raw first, then percent-decoded in case %3D padding was encoded)
                ConfigLinkParser.safeBase64Decode(rawUserInfo)
                    ?: ConfigLinkParser.safeBase64Decode(percentDecoded)
            }
        } else {
            // Legacy full-Base64: base64(method:password@host:port)
            val decoded = ConfigLinkParser.safeBase64Decode(mainPart) ?: return null
            if (!decoded.contains("@")) return null
            decoded.substringBeforeLast("@")
        } ?: return null

        val colonIdx = decodedAuth.indexOf(':')
        if (colonIdx <= 0) return null
        val method = decodedAuth.substring(0, colonIdx).trim()
        val password = decodedAuth.substring(colonIdx + 1)
        if (method.isBlank() || password.isEmpty()) return null
        return Pair(method, password)
    }

    private fun buildStreamSettingsFromUri(
        uri: ParsedProxyUri,
        fallbackHost: String,
        useFragment: Boolean,
        defaultSecurity: String = "none"
    ): JSONObject? {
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
        val fp = uri.getQueryParameter("fp").orEmpty().trim()
        val alpn = uri.getQueryParameter("alpn").orEmpty().trim()
        val pcs = uri.getQueryParameter("pcs").orEmpty().trim()
        val vcn = uri.getQueryParameter("vcn").orEmpty().trim()
        val pbk = uri.getQueryParameter("pbk").orEmpty().trim()
        val sid = uri.getQueryParameter("sid").orEmpty().trim()
        val spx = uri.getQueryParameter("spx").orEmpty().trim()
        val pqv = uri.getQueryParameter("pqv").orEmpty().trim()
        val extra = uri.getQueryParameter("extra").orEmpty().trim()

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
            pinnedPeerCertSha256 = pcs,
            verifyPeerCertByName = vcn,
            realityPbk = pbk,
            realitySid = sid,
            realitySpx = spx,
            realityPqv = pqv,
            xhttpMode = mode,
            xhttpExtraJson = extra,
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
        pinnedPeerCertSha256: String,
        verifyPeerCertByName: String,
        realityPbk: String,
        realitySid: String,
        realitySpx: String,
        realityPqv: String,
        xhttpMode: String,
        xhttpExtraJson: String,
        useFragment: Boolean
    ): JSONObject? {
        val normalizedNet = when (network.lowercase().trim()) {
            "", "tcp", "raw" -> "tcp"
            "ws", "websocket" -> "ws"
            "xhttp", "splithttp" -> "xhttp"
            "grpc" -> "grpc"
            "httpupgrade" -> "httpupgrade"
            "kcp", "mkcp" -> "kcp"
            else -> return null // Unsupported/removed transports (e.g., removed h2/quic)
        }

        val normalizedSecurity = when (security.lowercase().trim()) {
            "", "none" -> "none"
            "tls", "xtls" -> "tls" // Legacy XTLS was removed in Xray v26 -> migrate to TLS
            "reality" -> "reality"
            else -> "none"
        }

        // Xray v26 REALITY strictly supports only RAW/TCP, XHTTP, and gRPC
        if (normalizedSecurity == "reality" && normalizedNet !in setOf("tcp", "xhttp", "grpc")) {
            return null
        }

        val safeFingerprint = normalizeFingerprint(fingerprint, forReality = normalizedSecurity == "reality")

        val stream = JSONObject().apply {
            put("network", normalizedNet)
            put("security", normalizedSecurity)
        }

        when (normalizedSecurity) {
            "tls" -> {
                stream.put("tlsSettings", JSONObject().apply {
                    if (sni.isNotBlank()) put("serverName", sni.trim())
                    // NEVER emit "allowInsecure": true — removed in Xray v26.12!
                    put("fingerprint", safeFingerprint)
                    if (alpn.isNotBlank()) {
                        val alpnList = alpn.split(",").map { it.trim() }.filter { it.isNotBlank() }
                        if (alpnList.isNotEmpty()) {
                            put("alpn", JSONArray().apply { alpnList.forEach { put(it) } })
                        }
                    }
                    if (pinnedPeerCertSha256.isNotBlank()) {
                        put("pinnedPeerCertSha256", pinnedPeerCertSha256)
                    }
                    if (verifyPeerCertByName.isNotBlank()) {
                        put("verifyPeerCertByName", verifyPeerCertByName)
                    }
                })
            }
            "reality" -> {
                val normalizedPbk = normalizeRawUrlBase64(realityPbk)
                if (!isValidBase64ByteLength(normalizedPbk, expectedBytes = 32)) {
                    return null
                }
                val normalizedSid = normalizeRealityShortId(realitySid)
                val normalizedSpx = normalizeRealitySpiderX(realitySpx)
                val normalizedPqv = normalizeRawUrlBase64(realityPqv)

                stream.put("realitySettings", JSONObject().apply {
                    if (sni.isNotBlank()) put("serverName", sni.trim())
                    put("fingerprint", safeFingerprint)
                    put("publicKey", normalizedPbk)
                    put("shortId", normalizedSid)
                    if (normalizedSpx.isNotEmpty()) {
                        put("spiderX", normalizedSpx)
                    }
                    if (normalizedPqv.isNotEmpty() && isValidBase64ByteLength(normalizedPqv, expectedBytes = 1952)) {
                        put("mldsa65Verify", normalizedPqv)
                    }
                })
            }
        }

        when (normalizedNet) {
            "ws" -> {
                stream.put("wsSettings", JSONObject().apply {
                    put("path", path.ifBlank { "/" })
                    if (hostHeader.isNotBlank()) {
                        put("host", hostHeader)
                    }
                })
            }
            "grpc" -> {
                stream.put("grpcSettings", JSONObject().apply {
                    put("serviceName", serviceName)
                    if (grpcAuthority.isNotBlank()) put("authority", grpcAuthority)
                    put("multiMode", grpcMultiMode)
                })
            }
            "httpupgrade" -> {
                stream.put("httpupgradeSettings", JSONObject().apply {
                    put("path", path.ifBlank { "/" })
                    if (hostHeader.isNotBlank()) put("host", hostHeader)
                })
            }
            "xhttp" -> {
                val safeMode = xhttpMode.lowercase().trim().takeIf { it in VALID_XHTTP_MODES } ?: "auto"
                stream.put("xhttpSettings", JSONObject().apply {
                    put("path", path.ifBlank { "/" })
                    put("mode", safeMode)
                    if (hostHeader.isNotBlank()) put("host", hostHeader)
                    if (xhttpExtraJson.isNotBlank()) {
                        runCatching { JSONObject(xhttpExtraJson) }.getOrNull()?.let { extraObj ->
                            put("extra", extraObj)
                        }
                    }
                })
            }
            "tcp" -> {
                // NEVER emit tcpSettings when headerType is blank or "none"
                if (headerType.equals("http", ignoreCase = true)) {
                    stream.put("tcpSettings", JSONObject().apply {
                        put("header", JSONObject().apply {
                            put("type", "http")
                            put("request", JSONObject().apply {
                                put("path", JSONArray().apply { put(path.ifBlank { "/" }) })
                                if (hostHeader.isNotBlank()) {
                                    put("headers", JSONObject().apply {
                                        put("Host", JSONArray().apply { put(hostHeader) })
                                    })
                                }
                            })
                        })
                    })
                }
            }
        }

        if (useFragment && (normalizedSecurity == "tls" || normalizedSecurity == "reality")) {
            stream.put("sockopt", JSONObject().apply {
                put("dialerProxy", "fragment")
                put("tcpKeepAliveIdle", 100)
                put("tcpNoDelay", true)
            })
        }

        return stream
    }

    private fun buildMultiplexObject(): JSONObject {
        return JSONObject().apply {
            put("maxInnerConns", 8)
            put("xudpMaxInnerConns", 8)
            put("xudpProxyUDP443", "reject")
        }
    }

    private fun normalizeVlessEncryption(raw: String): String {
        if (raw.isBlank() || raw.equals("none", ignoreCase = true)) return "none"
        // Support Xray v26 VLESS Encryption (mlkem768x25519plus.*)
        return if (raw.startsWith("mlkem768x25519plus.")) raw else "none"
    }

    private fun normalizeShadowsocksMethod(rawMethod: String): String? {
        val lower = rawMethod.trim().lowercase()
        return if (lower in VALID_SHADOWSOCKS_CIPHERS) lower else null
    }

    private fun normalizeFingerprint(rawFp: String, forReality: Boolean): String {
        val lower = rawFp.trim().lowercase()
        if (lower in VALID_UTLS_FINGERPRINTS) return lower
        // Never allow empty / "unsafe" / "golang" / "hellogolang" / unknown values
        return if (forReality) "chrome" else "chrome"
    }

    internal fun normalizeRawUrlBase64(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return ""
        return buildString(trimmed.length) {
            for (ch in trimmed) {
                when (ch) {
                    '+' -> append('-')
                    '/' -> append('_')
                    '=', ' ', '\r', '\n', '\t' -> Unit
                    else -> append(ch)
                }
            }
        }
    }

    private fun isValidBase64ByteLength(rawUrlB64: String, expectedBytes: Int): Boolean {
        if (rawUrlB64.isEmpty()) return false
        val bytes = ConfigLinkParser.safeBase64DecodeBytes(rawUrlB64) ?: return false
        return bytes.size == expectedBytes
    }

    internal fun normalizeRealityShortId(rawSid: String): String {
        val cleaned = rawSid.trim().lowercase()
        if (cleaned.isEmpty()) return ""
        if (cleaned.length > 16) return ""
        if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' }) return ""
        // Xray hex.Decode rejects odd-length hex strings; pad trailing '0' if odd and < 16
        return if (cleaned.length % 2 == 1) {
            if (cleaned.length < 16) "${cleaned}0" else cleaned.dropLast(1)
        } else {
            cleaned
        }
    }

    internal fun normalizeRealitySpiderX(rawSpx: String): String {
        val trimmed = rawSpx.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }

    private fun isLoopbackOrUnspecifiedHost(host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
        return h == "localhost" ||
            h == "0.0.0.0" ||
            h == "::" ||
            h == "::1" ||
            h.startsWith("127.")
    }

    internal fun isPrivateOrLocalAddress(host: String): Boolean {
        val h = host.trim().lowercase().removePrefix("[").removeSuffix("]").removeSuffix(".")
        if (isLoopbackOrUnspecifiedHost(h)) return true
        if (h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.")) return true
        if (h.startsWith("172.")) {
            val second = h.substringAfter("172.").substringBefore('.').toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        if (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:")) return true
        return h.endsWith(".local") || h.endsWith(".lan") || h.endsWith(".internal") || h.endsWith(".localhost")
    }

    private fun JSONObject.optSafeString(key: String): String {
        if (!has(key) || isNull(key)) return ""
        return runCatching { opt(key)?.toString().orEmpty() }.getOrDefault("")
    }
}
