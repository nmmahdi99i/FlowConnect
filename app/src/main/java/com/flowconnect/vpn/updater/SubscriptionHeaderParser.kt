package com.flowconnect.vpn.updater

import android.util.Base64
import java.net.URLDecoder

data class ParsedSubscriptionMeta(
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireTimestampSec: Long = 0L,
    val profileTitle: String? = null,
    val updateIntervalHours: Int? = null,
    val announcement: String = ""
)

object SubscriptionHeaderParser {

    fun parse(headers: Map<String, String>): ParsedSubscriptionMeta {
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L

        val userInfo = headers["subscription-userinfo"]
        if (!userInfo.isNullOrBlank()) {
            userInfo.split(";").forEach { part ->
                val pair = part.split("=", limit = 2)
                if (pair.size == 2) {
                    val key = pair[0].trim().lowercase()
                    val value = pair[1].trim().toLongOrNull() ?: return@forEach
                    when (key) {
                        "upload" -> upload = value.coerceAtLeast(0L)
                        "download" -> download = value.coerceAtLeast(0L)
                        "total" -> total = value.coerceAtLeast(0L)
                        "expire" -> expire = value.coerceAtLeast(0L)
                    }
                }
            }
        }

        val rawTitle = headers["profile-title"]
        val decodedTitle = rawTitle?.let { decodeHeaderText(it) }?.takeIf { it.isNotBlank() }

        val intervalHours = headers["profile-update-interval"]?.trim()?.toIntOrNull()

        val announce = headers["announce"]?.let { decodeHeaderText(it) }
            ?: headers["x-announce"]?.let { decodeHeaderText(it) }
            ?: ""

        return ParsedSubscriptionMeta(
            uploadBytes = upload,
            downloadBytes = download,
            totalBytes = total,
            expireTimestampSec = expire,
            profileTitle = decodedTitle,
            updateIntervalHours = intervalHours,
            announcement = announce.trim()
        )
    }

    private fun decodeHeaderText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("base64:", ignoreCase = true)) {
            val b64 = trimmed.substringAfter(":").trim()
            return runCatching {
                String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrDefault(trimmed)
        }
        return runCatching {
            URLDecoder.decode(trimmed, "UTF-8")
        }.getOrDefault(trimmed)
    }
}
