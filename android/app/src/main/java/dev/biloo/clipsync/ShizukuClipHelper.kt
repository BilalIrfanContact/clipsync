package dev.biloo.clipsync

import android.os.ParcelFileDescriptor
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged shell process (UID 2000) so we can read protected
 * content:// image URIs from other apps (like Chrome or Android screenshots) when copied.
 */
class ShizukuClipHelper : IShizukuClipHelper.Stub() {
    override fun destroy() {
        exitProcess(0)
    }

    override fun readContentUri(uriString: String?): ParcelFileDescriptor? {
        if (uriString.isNullOrBlank() || !uriString.startsWith("content://")) {
            return null
        }

        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]

        Thread {
            try {
                val proc = ProcessBuilder("content", "read", "--uri", uriString)
                    .redirectErrorStream(false)
                    .start()
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                    proc.inputStream.copyTo(out)
                }
                proc.waitFor()
            } catch (_: Throwable) {
                runCatching { writeEnd.close() }
            }
        }.start()

        return readEnd
    }
}
