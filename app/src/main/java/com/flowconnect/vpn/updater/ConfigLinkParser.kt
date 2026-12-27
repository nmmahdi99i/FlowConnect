package com.flowconnect.vpn.updater

import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ProtocolType
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLDecoder

/**
 * Pure-Kotlin URI representation for proxy links (VLESS, Trojan, SS).
 * Avoids android.net.Uri quirks with IPv6 hosts, unencoded fragments, and JVM unit testing.
 */
data class ParsedProxyUri(
    val scheme: String,
    val userInfo: String,
    val host: String,
    val port: Int,
    val queryParams: Map<String, String>,
    val fragment: String
) {
    fun getQueryParameter(key: String): String? {
        return queryParams[key] ?: queryParams.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
    }
}

object ConfigLinkParser {

    private val supportedSchemes = listOf("vless://", "vmess://", "trojan://", "ss://")

    fun isDirectConfigUri(text: String): Boolean {
        val cleaned = stripBom(text).trim()
        return supportedSchemes.any { cleaned.startsWith(it, ignoreCase = true) }
    }

    /**
     * Parses a raw or Base64-encoded subscription payload into deduplicated ServerNodeEntities.
     * Preserves every server's exact original remark (falling back to host:port only if empty).
     * Performs ZERO location/country guessing or name rewriting.
     */
    fun parseSubscriptionPayload(
        subscriptionId: Long,
        rawPayload: String
    ): List<ServerNodeEntity> {
        val decodedText = decodePayloadIfBase64(stripBom(rawPayload))
        val lines = decodedText
            .lineSequence()
            .map { stripBom(it).trim() }
            .filter { line -> supportedSchemes.any { line.startsWith(it, ignoreCase = true) } }
            .distinct()
            .toList()

        val result = mutableListOf<ServerNodeEntity>()
        lines.forEachIndexed { index, uri ->
            val node = parseSingleUri(subscriptionId, uri, index)
            if (node != null && node.address.isNotBlank() && node.port in 1..65535) {
                result.add(node)
            }
        }
        return result
    }

    fun stripBom(text: String): String {
        return text.removePrefix("\uFEFF")
    }

    private fun decodePayloadIfBase64(raw: String): String {
        val trimmed = raw.trim()
        if (supportedSchemes.any { trimmed.contains(it, ignoreCase = true) }) {
            return trimmed
        }
        val decoded = safeBase64Decode(trimmed)
        if (decoded != null && supportedSchemes.any { decoded.contains(it, ignoreCase = true) }) {
            return stripBom(decoded)
        }
        // Handle occasional double-encoded payloads
        if (decoded != null) {
            val doubleDecoded = safeBase64Decode(decoded.trim())
            if (doubleDecoded != null && supportedSchemes.any { doubleDecoded.contains(it, ignoreCase = true) }) {
                return stripBom(doubleDecoded)
            }
        }
        return trimmed
    }

    fun parseSingleUri(subscriptionId: Long, rawUri: String, sortOrder: Int): ServerNodeEntity? {
        val trimmed = stripBom(rawUri).trim()
        return when {
            trimmed.startsWith("vless://", ignoreCase = true) ->
                parseVlessOrTrojan(subscriptionId, trimmed, ProtocolType.VLESS, sortOrder)
            trimmed.startsWith("trojan://", ignoreCase = true) ->
                parseVlessOrTrojan(subscriptionId, trimmed, ProtocolType.TROJAN, sortOrder)
            trimmed.startsWith("vmess://", ignoreCase = true) ->
                parseVmess(subscriptionId, trimmed, sortOrder)
            trimmed.startsWith("ss://", ignoreCase = true) ->
                parseShadowsocks(subscriptionId, trimmed, sortOrder)
            else -> null
        }
    }

    fun parseProxyUri(rawUri: String): ParsedProxyUri? {
        val schemeIdx = rawUri.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = rawUri.substring(0, schemeIdx).lowercase()
        val afterScheme = rawUri.substring(schemeIdx + 3)

        val hashIdx = afterScheme.indexOf('#')
        val beforeHash = if (hashIdx >= 0) afterScheme.substring(0, hashIdx) else afterScheme
        val rawFragment = if (hashIdx >= 0) afterScheme.substring(hashIdx + 1) else ""

        val queryIdx = beforeHash.indexOf('?')
        val authorityAndPath = if (queryIdx >= 0) beforeHash.substring(0, queryIdx) else beforeHash
        val rawQuery = if (queryIdx >= 0) beforeHash.substring(queryIdx + 1) else ""

        val slashIdx = authorityAndPath.indexOf('/')
        val authority = if (slashIdx >= 0) authorityAndPath.substring(0, slashIdx) else authorityAndPath

        val atIdx = authority.lastIndexOf('@')
        val rawUserInfo = if (atIdx >= 0) authority.substring(0, atIdx) else ""
        val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority

        val (host, port) = splitHostAndPort(hostPort) ?: return null
        if (host.isBlank() || port !in 1..65535) return null

        val queryParams = linkedMapOf<String, String>()
        if (rawQuery.isNotBlank()) {
            rawQuery.split('&').forEach { pair ->
                if (pair.isBlank()) return@forEach
                val eqIdx = pair.indexOf('=')
                if (eqIdx > 0) {
                    // Use plusAsSpace = false so '+' in Base64 pbk, encryption, path, and spx is NEVER corrupted into space!
                    val key = decodePercent(pair.substring(0, eqIdx), plusAsSpace = false)
                    val value = decodePercent(pair.substring(eqIdx + 1), plusAsSpace = false)
                    queryParams[key] = value
                } else {
                    queryParams[decodePercent(pair, plusAsSpace = false)] = ""
                }
            }
        }

        return ParsedProxyUri(
            scheme = scheme,
            userInfo = decodePercent(rawUserInfo, plusAsSpace = false),
            host = host,
            port = port,
            queryParams = queryParams,
            fragment = decodePercent(rawFragment, plusAsSpace = false).trim()
        )
    }

    private fun parseVlessOrTrojan(
        subscriptionId: Long,
        rawUri: String,
        protocol: ProtocolType,
        sortOrder: Int
    ): ServerNodeEntity? {
        return runCatching {
            val parsed = parseProxyUri(rawUri) ?: return null
            val security = parsed.getQueryParameter("security")?.uppercase().orEmpty()
            val network = parsed.getQueryParameter("type")?.uppercase()?.ifBlank { "TCP" } ?: "TCP"

            val tagParts = buildList {
                add(protocol.name)
                if (security.isNotBlank() && security != "NONE") add(security)
                if (network.isNotBlank()) add(network)
            }

            val displayName = parsed.fragment.ifBlank { "${parsed.host}:${parsed.port}" }
            ServerNodeEntity(
                subscriptionId = subscriptionId,
                protocol = protocol,
                rawUri = rawUri,
                name = displayName,
                address = parsed.host,
                port = parsed.port,
                transportTag = tagParts.joinToString(" • "),
                sortOrder = sortOrder
            )
        }.getOrNull()
    }

    private fun parseVmess(
        subscriptionId: Long,
        rawUri: String,
        sortOrder: Int
    ): ServerNodeEntity? {
        return runCatching {
            val encoded = rawUri.substringAfter("vmess://").substringBefore("#").trim()
            val jsonText = safeBase64Decode(encoded) ?: return null
            val obj = JSONObject(stripBom(jsonText))

            val host = obj.optSafeString("add").trim()
            val port = obj.optSafeInt("port") ?: return null
            if (host.isBlank() || port !in 1..65535) return null

            val rawName = obj.optSafeString("ps").trim()
            val net = obj.optSafeString("net").uppercase().ifBlank { "TCP" }
            val tls = obj.optSafeString("tls").uppercase()

            val tagParts = buildList {
                add("VMESS")
                if (tls.isNotBlank() && tls != "NONE") add(tls)
                if (net.isNotBlank()) add(net)
            }

            val displayName = rawName.ifBlank { "$host:$port" }
            ServerNodeEntity(
                subscriptionId = subscriptionId,
                protocol = ProtocolType.VMESS,
                rawUri = rawUri,
                name = displayName,
                address = host,
                port = port,
                transportTag = tagParts.joinToString(" • "),
                sortOrder = sortOrder
            )
        }.getOrNull()
    }

    private fun parseShadowsocks(
        subscriptionId: Long,
        rawUri: String,
        sortOrder: Int
    ): ServerNodeEntity? {
        return runCatching {
            val withoutScheme = rawUri.substringAfter("ss://")
            val hashIdx = withoutScheme.indexOf('#')
            val beforeHash = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
            val rawFragment = if (hashIdx >= 0) withoutScheme.substring(hashIdx + 1) else ""
            val remark = decodePercent(rawFragment, plusAsSpace = false).trim()

            val mainPart = beforeHash.substringBefore("?").trim().removeSuffix("/")
            val hostPort = if (mainPart.contains("@")) {
                mainPart.substringAfterLast("@")
            } else {
                val decoded = safeBase64Decode(mainPart) ?: return null
                if (!decoded.contains("@")) return null
                decoded.substringAfterLast("@")
            }

            val (host, port) = splitHostAndPort(hostPort) ?: return null
            if (host.isBlank() || port !in 1..65535) return null

            val displayName = remark.ifBlank { "$host:$port" }
            ServerNodeEntity(
                subscriptionId = subscriptionId,
                protocol = ProtocolType.SHADOWSOCKS,
                rawUri = rawUri,
                name = displayName,
                address = host,
                port = port,
                transportTag = "SS • TCP",
                sortOrder = sortOrder
            )
        }.getOrNull()
    }

    fun splitHostAndPort(hostPort: String): Pair<String, Int>? {
        val cleaned = hostPort.trim().removeSuffix("/")
        if (cleaned.isEmpty()) return null
        return if (cleaned.startsWith("[")) {
            val endBracket = cleaned.indexOf(']')
            if (endBracket == -1) return null
            val host = cleaned.substring(1, endBracket).trim()
            val afterBracket = cleaned.substring(endBracket + 1)
            val port = if (afterBracket.startsWith(":")) {
                afterBracket.substring(1).toIntOrNull()
            } else {
                null
            } ?: return null
            Pair(host, port)
        } else {
            val lastColon = cleaned.lastIndexOf(':')
            if (lastColon <= 0) return null
            val host = cleaned.substring(0, lastColon).trim()
            val port = cleaned.substring(lastColon + 1).toIntOrNull() ?: return null
            Pair(host, port)
        }
    }

    /**
     * Percent-decodes UTF-8 strings safely.
     * For fragments (server names), plusAsSpace = false preserves literal '+' characters (e.g., "Server+1").
     */
    fun decodePercent(input: String, plusAsSpace: Boolean = false): String {
        if (input.isEmpty()) return ""
        return runCatching {
            val prepared = if (plusAsSpace) input else input.replace("+", "%2B")
            URLDecoder.decode(prepared, "UTF-8")
        }.getOrDefault(input)
    }

    /**
     * Pure-Kotlin RFC-4648 Base64 decoder supporting standard, URL-safe, unpadded,
     * and whitespace-containing Base64 strings. Compatible with API 24+ and pure JVM unit tests.
     */
    fun safeBase64DecodeBytes(input: String): ByteArray? {
        val cleaned = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '-' -> append('+')
                    '_' -> append('/')
                    '\r', '\n', ' ', '\t' -> Unit
                    else -> append(ch)
                }
            }
        }
        if (cleaned.isEmpty()) return null

        val out = ByteArrayOutputStream((cleaned.length * 3) / 4)
        var buffer = 0
        var bitsCollected = 0

        for (ch in cleaned) {
            if (ch == '=') break
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+' -> 62
                '/' -> 63
                else -> return null
            }
            buffer = (buffer shl 6) or v
            bitsCollected += 6
            if (bitsCollected >= 8) {
                bitsCollected -= 8
                out.write((buffer ushr bitsCollected) and 0xFF)
            }
        }

        val bytes = out.toByteArray()
        return if (bytes.isEmpty()) null else bytes
    }

    fun safeBase64Decode(input: String): String? {
        val bytes = safeBase64DecodeBytes(input) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    private fun JSONObject.optSafeString(key: String): String {
        if (!has(key) || isNull(key)) return ""
        return runCatching { opt(key)?.toString().orEmpty() }.getOrDefault("")
    }

    private fun JSONObject.optSafeInt(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        return runCatching {
            val raw = opt(key) ?: return@runCatching null
            when (raw) {
                is Number -> raw.toInt()
                else -> raw.toString().trim().toIntOrNull()
            }
        }.getOrNull()
    }
}
