package com.metube.player

import android.app.Application
import android.graphics.Bitmap
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.intercept.Interceptor
import coil.memory.MemoryCache
import com.metube.player.data.local.DownloadManager
import com.metube.player.data.local.ExtractorPrefs
import com.metube.player.data.local.FeedDiskCache
import com.metube.player.data.local.LibraryStore
import com.metube.player.data.network.PolicyScope
import com.metube.player.data.network.SecureHttp
import com.metube.player.data.network.UrlPolicy
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MeTubeApplication : Application(), ImageLoaderFactory {
    private val initScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        private const val CRASH_FILE = "last_crash.txt"

        fun readLastCrash(context: android.content.Context): String? {
            return try {
                val f = java.io.File(context.applicationContext.filesDir, CRASH_FILE)
                if (f.exists()) f.readText(Charsets.UTF_8).takeIf { it.isNotBlank() } else null
            } catch (_: Throwable) {
                null
            }
        }

        fun clearLastCrash(context: android.content.Context) {
            runCatching { java.io.File(context.applicationContext.filesDir, CRASH_FILE).delete() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        com.metube.player.security.AppIntegrityGuard.expectedReleaseCertSha256 =
            "B2:A6:0C:4D:D2:65:A2:46:3A:86:34:5E:5D:E0:0F:AC:EB:61:CA:EB:8E:60:9D:C5:3E:66:F7:FD:24:35:F3:6A"
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = java.io.StringWriter()
                throwable.printStackTrace(java.io.PrintWriter(sw))
                val trace = "Thread: ${thread.name}\n" + sw.toString()
                java.io.File(filesDir, CRASH_FILE).writeText(trace.take(16_000), Charsets.UTF_8)
            } catch (_: Throwable) {}
            prevHandler?.uncaughtException(thread, throwable)
        }
        try { ExtractorPrefs.init(this) } catch (_: Throwable) {}
        initScope.launch {
            try { FeedDiskCache.init(this@MeTubeApplication) } catch (_: Throwable) {}
            try { com.metube.player.data.local.ShortsSeenStore.init(this@MeTubeApplication) } catch (_: Throwable) {}
            try { com.metube.player.data.local.LocalTasteProfileStore.init(this@MeTubeApplication) } catch (_: Throwable) {}
            try { DownloadManager.init(this@MeTubeApplication) } catch (_: Throwable) {}
            try { LibraryStore.init(this@MeTubeApplication) } catch (_: Throwable) {}
            try {
                val hrs = ExtractorPrefs.getSubCheckIntervalHours()
                if (hrs > 0) com.metube.player.data.local.SubscriptionCheckJobService.scheduleOrCancel(this@MeTubeApplication, hrs)
            } catch (_: Throwable) {}
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .bitmapConfig(Bitmap.Config.ARGB_8888)
            .allowRgb565(false)
            .okHttpClient {
                SecureHttp.newBuilder(PolicyScope.IMAGE).build()
            }
            .components {
                add(Interceptor { chain ->
                    val data = chain.request.data
                    val urlStr = when (data) {
                        is String -> data
                        is android.net.Uri -> data.toString()
                        is okhttp3.HttpUrl -> data.toString()
                        else -> null
                    }
                    if (urlStr != null && (urlStr.startsWith("http://") || urlStr.startsWith("https://"))) {
                        if (!UrlPolicy.isAllowed(urlStr, PolicyScope.IMAGE)) {
                            throw IOException("Blocked image URL violating IMAGE policy: $urlStr")
                        }
                    }
                    chain.proceed(chain.request)
                })
            }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.10)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(96L * 1024 * 1024)
                    .build()
            }
            .crossfade(true)
            .respectCacheHeaders(false)
            .build()
    }
}
