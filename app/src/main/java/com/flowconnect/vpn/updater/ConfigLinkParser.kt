package com.flowconnect.vpn.updater

import android.net.Uri
import android.util.Base64
import com.flowconnect.vpn.data.local.entity.ServerNodeEntity
import com.flowconnect.vpn.data.model.ProtocolType
import com.google.gson.JsonParser
import java.net.URLDecoder

object ConfigLinkParser {

    private val supportedSchemes = listOf("vless://", "vmess://", "trojan://", "ss://")

    fun isDirectConfigUri(text: String): Boolean {
        val trimmed = text.trim()
        return supportedSchemes.any { trimmed.startsWith(it, ignoreCase = true) }
    }

    /**
     * Parses a raw or Base64-encoded subscription payload into clean, deduplicated ServerNodeEntities.
     */
    fun parseSubscriptionPayload(
        subscriptionId: Long,
        rawPayload: String
    ): List<ServerNodeEntity> {
        val decodedText = decodePayloadIfBase64(rawPayload)
        val lines = decodedText
            .lineSequence()
            .map { it.trim() }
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

    private fun decodePayloadIfBase64(raw: String): String {
        val trimmed = raw.trim()
        if (supportedSchemes.any { trimmed.contains(it, ignoreCase = true) }) {
            return trimmed
        }
        val decoded = safeBase64Decode(trimmed)
        if (decoded != null && supportedSchemes.any { decoded.contains(it, ignoreCase = true) }) {
            return decoded
        }
        // Handle occasional double-encoded payloads
        if (decoded != null) {
            val doubleDecoded = safeBase64Decode(decoded.trim())
            if (doubleDecoded != null && supportedSchemes.any { doubleDecoded.contains(it, ignoreCase = true) }) {
                return doubleDecoded
            }
        }
        return trimmed
    }

    fun parseSingleUri(subscriptionId: Long, rawUri: String, sortOrder: Int): ServerNodeEntity? {
        return when {
            rawUri.startsWith("vless://", ignoreCase = true) -> parseVlessOrTrojan(subscriptionId, rawUri, ProtocolType.VLESS, sortOrder)
            rawUri.startsWith("trojan://", ignoreCase = true) -> parseVlessOrTrojan(subscriptionId, rawUri, ProtocolType.TROJAN, sortOrder)
            rawUri.startsWith("vmess://", ignoreCase = true) -> parseVmess(subscriptionId, rawUri, sortOrder)
            rawUri.startsWith("ss://", ignoreCase = true) -> parseShadowsocks(subscriptionId, rawUri, sortOrder)
            else -> null
        }
    }

    private fun parseVlessOrTrojan(
        subscriptionId: Long,
        rawUri: String,
        protocol: ProtocolType,
        sortOrder: Int
    ): ServerNodeEntity? {
        return runCatching {
            val parsed = Uri.parse(rawUri)
            val host = parsed.host?.trim().orEmpty()
            val port = parsed.port.takeIf { it > 0 } ?: 443
            val rawName = decodeUrlFragment(parsed.fragment)
            val security = parsed.getQueryParameter("security")?.uppercase().orEmpty()
            val network = parsed.getQueryParameter("type")?.uppercase() ?: "TCP"

            val tagParts = buildList {
                add(protocol.name)
                if (security.isNotBlank() && security != "NONE") add(security)
                if (network.isNotBlank()) add(network)
            }

            val identity = ServerNameCleaner.clean(rawName, host, sortOrder)
            ServerNodeEntity(
                subscriptionId = subscriptionId,
                protocol = protocol,
                rawUri = rawUri,
                rawName = rawName.ifBlank { identity.cleanName },
                cleanName = identity.cleanName,
                countryCode = identity.countryCode,
                flagEmoji = identity.flagEmoji,
                address = host,
                port = port,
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
            val encoded = rawUri.substringAfter("vmess://").trim()
            val jsonText = safeBase64Decode(encoded) ?: return null
            val obj = JsonParser.parseString(jsonText).asJsonObject
            val host = obj.get("add")?.asString?.trim().orEmpty()
            val port = obj.get("port")?.asString?.toIntOrNull() ?: return null
            val rawName = obj.get("ps")?.asString?.trim().orEmpty()
            val net = obj.get("net")?.asString?.uppercase() ?: "TCP"
            val tls = obj.get("tls")?.asString?.uppercase().orEmpty()

            val tagParts = buildList {
                add("VMESS")
                if (tls.isNotBlank() && tls != "NONE") add(tls)
                if (net.isNotBlank()) add(net)
            }

            val identity = ServerNameCleaner.clean(rawName, host, sortOrder)
            ServerNodeEntity(
                subscriptionId = subscriptionId,
                protocol = ProtocolType.VMESS,
                rawUri = rawUri,
                rawName = rawName.ifBlank { identity.cleanName },
                cleanName = identity.cleanName,
                countryCode = identity.countryCode,
                flagEmoji = identity.flagEmoji,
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
            val fragmentPart = withoutScheme.substringAfter("#", "")
            val rawName = decodeUrlFragment(fragmentPart)
            val mainPart = withoutScheme.substringBefore("#").substringBefore("?")

            val hostPort = if (mainPart.contains("@")) {
                mainPart.substringAfter("@")
            } else {
                val decoded = safeBase64Decode(mainPart) ?: return null
                decoded.substringAfter("@")
            }

            val (host, port) = splitHostAndPort(hostPort) ?: return null
            val identity = ServerNameCleaner.clean(rawName, host, sortOrder)
            ServerNodeEntity(
                subscriptionId = subscriptionId,
                protocol = ProtocolType.SHADOWSOCKS,
                rawUri = rawUri,
                rawName = rawName.ifBlank { identity.cleanName },
                cleanName = identity.cleanName,
                countryCode = identity.countryCode,
                flagEmoji = identity.flagEmoji,
                address = host,
                port = port,
                transportTag = "SS • TCP",
                sortOrder = sortOrder
            )
        }.getOrNull()
    }

    private fun splitHostAndPort(hostPort: String): Pair<String, Int>? {
        val cleaned = hostPort.trim().removeSuffix("/")
        return if (cleaned.startsWith("[")) {
            val endBracket = cleaned.indexOf(']')
            if (endBracket == -1) return null
            val host = cleaned.substring(1, endBracket)
            val port = cleaned.substring(endBracket + 1).removePrefix(":").toIntOrNull() ?: return null
            Pair(host, port)
        } else {
            val lastColon = cleaned.lastIndexOf(':')
            if (lastColon == -1) return null
            val host = cleaned.substring(0, lastColon)
            val port = cleaned.substring(lastColon + 1).toIntOrNull() ?: return null
            Pair(host, port)
        }
    }

    private fun decodeUrlFragment(fragment: String?): String {
        if (fragment.isNullOrBlank()) return ""
        return runCatching { URLDecoder.decode(fragment, "UTF-8") }.getOrDefault(fragment)
    }

    fun safeBase64Decode(input: String): String? {
        val cleaned = input
            .replace("\r", "")
            .replace("\n", "")
            .replace(" ", "")
            .replace('-', '+')
            .replace('_', '/')
        val padded = when (cleaned.length % 4) {
            2 -> "$cleaned=="
            3 -> "$cleaned="
            else -> cleaned
        }
        return runCatching {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
    }
}
