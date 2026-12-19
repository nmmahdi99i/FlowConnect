package com.flowconnect.vpn.vpn

import android.content.Context
import com.flowconnect.vpn.core.LogBus
import java.io.File

/**
 * Copies bundled geoip.dat and geosite.dat from APK assets into app filesDir for Xray.
 * Uses atomic temp-file writes so partial extractions never leave corrupted files.
 */
object GeoAssetManager {

    private val geoFiles = listOf("geoip.dat", "geosite.dat")

    @Synchronized
    fun ensureGeoAssetsExtracted(context: Context): File {
        val assetDir = File(context.applicationContext.filesDir, "xray_assets").apply {
            if (!exists()) mkdirs()
        }
        val apkAssets = runCatching { context.assets.list("")?.toSet() ?: emptySet() }
            .getOrDefault(emptySet())

        for (fileName in geoFiles) {
            val target = File(assetDir, fileName)
            if ((!target.exists() || target.length() <= 1024L) && apkAssets.contains(fileName)) {
                runCatching {
                    val tmp = File(assetDir, "$fileName.tmp")
                    context.assets.open(fileName).use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (tmp.length() > 1024L) {
                        if (target.exists()) target.delete()
                        tmp.renameTo(target)
                        LogBus.info("GeoAssets", "Extracted $fileName (${target.length()} bytes)")
                    } else {
                        tmp.delete()
                    }
                }.onFailure {
                    LogBus.error("GeoAssets", "Failed to extract $fileName: ${it.message}")
                }
            }
        }
        return assetDir
    }

    fun hasGeoIp(context: Context): Boolean {
        val f = File(File(context.applicationContext.filesDir, "xray_assets"), "geoip.dat")
        return f.exists() && f.length() > 1024L
    }

    fun hasGeoSite(context: Context): Boolean {
        val f = File(File(context.applicationContext.filesDir, "xray_assets"), "geosite.dat")
        return f.exists() && f.length() > 1024L
    }
}
