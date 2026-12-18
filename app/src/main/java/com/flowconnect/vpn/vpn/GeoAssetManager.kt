package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.core.LogBus
import java.io.File

/**
 * Copies optional geoip.dat and geosite.dat from APK assets into app filesDir for Xray.
 * If they are not bundled yet, FlowConnect safely falls back to built-in routing rules
 * without crashing the Xray core.
 */
object GeoAssetManager {

    private val geoFiles = listOf("geoip.dat", "geosite.dat")

    fun ensureGeoAssetsExtracted(context: Context): File {
        val assetDir = File(context.filesDir, "xray_assets").apply {
            if (!exists()) mkdirs()
        }
        val apkAssets = runCatching { context.assets.list("")?.toSet() ?: emptySet() }
            .getOrDefault(emptySet())

        for (fileName in geoFiles) {
            val target = File(assetDir, fileName)
            if (!target.exists() && apkAssets.contains(fileName)) {
                runCatching {
                    context.assets.open(fileName).use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    LogBus.info("GeoAssets", "Extracted $fileName to ${target.absolutePath}")
                }.onFailure {
                    LogBus.error("GeoAssets", "Failed to extract $fileName: ${it.message}")
                }
            }
        }
        return assetDir
    }

    fun hasGeoIp(context: Context): Boolean {
        val f = File(File(context.filesDir, "xray_assets"), "geoip.dat")
        return f.exists() && f.length() > 1024L
    }

    fun hasGeoSite(context: Context): Boolean {
        val f = File(File(context.filesDir, "xray_assets"), "geosite.dat")
        return f.exists() && f.length() > 1024L
    }
}
