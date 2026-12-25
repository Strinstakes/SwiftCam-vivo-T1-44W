package com.swiftcam.vivo

import android.app.Application
import android.content.ComponentCallbacks2
import java.io.File

class SwiftCamApp : Application() {

    override fun onCreate() {
        super.onCreate()
        clearTransientCaches()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            clearTransientCaches()
        }
    }

    fun clearTransientCaches(): Long {
        var freed = 0L
        freed += purgeDirContents(cacheDir)
        externalCacheDir?.let { freed += purgeDirContents(it) }
        return freed
    }

    fun computeAppCacheBytes(): Long {
        var total = dirSize(cacheDir)
        externalCacheDir?.let { total += dirSize(it) }
        return total
    }

    private fun purgeDirContents(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            // Keep ART/system profile folders if present, purge any app temp files
            val name = child.name
            if (name == "oat" || name == "org.chromium.android_webview") return@forEach
            freed += deleteRecursively(child)
        }
        return freed
    }

    private fun deleteRecursively(file: File): Long {
        var size = 0L
        if (file.isDirectory) {
            file.listFiles()?.forEach { size += deleteRecursively(it) }
            file.delete()
        } else {
            size = file.length()
            file.delete()
        }
        return size
    }

    private fun dirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        dir.listFiles()?.forEach { child ->
            total += if (child.isDirectory) dirSize(child) else child.length()
        }
        return total
    }
}
