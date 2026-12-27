package dev.biloo.clipsync

import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor

/**
 * Watches MediaStore for newly saved Android screenshots (Pictures/Screenshots) and forwards them
 * so taking a screenshot on the phone immediately updates the laptop clipboard, matching Gboard's UX.
 */
class ScreenshotWatcher(
    private val context: Context,
    private val ioExecutor: Executor,
    private val onScreenshotReady: (mime: String, bytes: ByteArray) -> Unit,
) {
    private var registered = false
    private var lastSeenId: Long = -1L
    private var startedAtSec: Long = 0L

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            ioExecutor.execute { checkForNewScreenshot() }
        }
    }

    fun start() {
        if (registered) return
        startedAtSec = System.currentTimeMillis() / 1000L
        ioExecutor.execute {
            lastSeenId = queryLatestScreenshot()?.id ?: -1L
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                observer,
            )
            registered = true
            Log.i(TAG, "Screenshot watcher active")
        }.onFailure {
            Log.w(TAG, "Could not register screenshot observer: ${it.message}")
        }
    }

    fun stop() {
        if (!registered) return
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        registered = false
    }

    private data class ScreenshotEntry(
        val id: Long,
        val mime: String,
        val dateAddedSec: Long,
    )

    private fun queryLatestScreenshot(): ScreenshotEntry? {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.IS_PENDING,
        )
        val selection = "${MediaStore.Images.Media.IS_PENDING} = 0 AND " +
            "(${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?)"
        val selectionArgs = arrayOf("%Screenshots%", "Screenshot%")
        val sortOrder = "${MediaStore.Images.Media._ID} DESC"

        return runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                val rawMime = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE))
                val dateAdded = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED))
                val mime = ClipProtocol.normalizeMime(rawMime) ?: "image/png"
                if (!mime.startsWith("image/")) return@use null
                ScreenshotEntry(id = id, mime = mime, dateAddedSec = dateAdded)
            }
        }.onFailure {
            Log.w(TAG, "MediaStore screenshot query failed (check READ_MEDIA_IMAGES): ${it.message}")
        }.getOrNull()
    }

    private fun checkForNewScreenshot() {
        val latest = queryLatestScreenshot() ?: return
        if (latest.id <= lastSeenId) return
        // Ignore old screenshots if lastSeenId wasn't initialized before the first onChange.
        if (lastSeenId < 0L && latest.dateAddedSec < startedAtSec - 5L) {
            lastSeenId = latest.id
            return
        }

        lastSeenId = latest.id
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, latest.id)
        val bytes = readBytes(uri) ?: return
        if (bytes.isEmpty() || bytes.size > ClipProtocol.MAX_BYTES) return

        Log.i(TAG, "Detected new Android screenshot (id=${latest.id}, ${latest.mime}, ${bytes.size} bytes)")
        onScreenshotReady(latest.mime, bytes)
    }

    private fun readBytes(uri: Uri): ByteArray? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > ClipProtocol.MAX_BYTES) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.onFailure {
            Log.w(TAG, "Failed reading screenshot bytes: ${it.message}")
        }.getOrNull()
    }

    companion object {
        private const val TAG = "ScreenshotWatcher"
    }
}
