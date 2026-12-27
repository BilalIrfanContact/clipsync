package dev.biloo.clipsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Persistent foreground service keeping a WebSocket open to Ubuntu over Tailscale and syncing
 * clipboard text + images in both directions via Shizuku.
 */
class ClipSyncService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private lateinit var clipboardManager: ClipboardManager
    private lateinit var shizukuBridge: ShizukuClipboardBridge
    private lateinit var screenshotWatcher: ScreenshotWatcher
    private var connectivityManager: ConnectivityManager? = null

    private var webSocket: WebSocket? = null
    private var connected = false
    private var stopped = false
    private var reconnectDelayMs = 1500L

    @Volatile
    private var lastRemoteHash: String? = null

    @Volatile
    private var lastSentHash: String? = null

    private val reconnectRunnable = Runnable { connectWebSocket() }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (!connected && !stopped) {
                reconnectDelayMs = 1000L
                scheduleReconnect(300L)
            }
        }

        override fun onLost(network: Network) {
            if (!stopped) {
                scheduleReconnect(1000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        shizukuBridge = ShizukuClipboardBridge(this) {
            ioExecutor.execute { readAndSendLocalClipboard() }
        }
        screenshotWatcher = ScreenshotWatcher(this, ioExecutor) { mime, bytes ->
            sendImageBytes(mime, bytes)
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Starting ClipSync…"))

        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivityManager?.registerNetworkCallback(req, networkCallback)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopped = true
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SEND_NOW -> {
                ioExecutor.execute { readAndSendLocalClipboard() }
                return START_STICKY
            }
            ACTION_RECONNECT -> {
                reconnectDelayMs = 1000L
                ensureShizukuStarted()
                syncScreenshotWatcherState()
                connectWebSocket()
                return START_STICKY
            }
        }

        stopped = false
        ensureShizukuStarted()
        syncScreenshotWatcherState()
        connectWebSocket()
        return START_STICKY
    }

    override fun onDestroy() {
        stopped = true
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        runCatching { webSocket?.close(1000, "Service stopped") }
        webSocket = null
        screenshotWatcher.stop()
        shizukuBridge.stop()
        ioExecutor.shutdownNow()
        updateStatusBroadcast("Stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureShizukuStarted() {
        if (!shizukuBridge.start()) {
            Log.w(TAG, "Shizuku not ready yet; phone -> laptop automatic sync waiting for Shizuku")
        }
    }

    private fun syncScreenshotWatcherState() {
        if (prefs().getBoolean(KEY_SYNC_SCREENSHOTS, true)) {
            screenshotWatcher.start()
        } else {
            screenshotWatcher.stop()
        }
    }

    private fun prefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun connectWebSocket() {
        if (stopped) return
        mainHandler.removeCallbacks(reconnectRunnable)

        val host = prefs().getString(KEY_HOST, "")?.trim().orEmpty()
        val token = prefs().getString(KEY_TOKEN, "")?.trim().orEmpty()
        if (host.isEmpty() || token.isEmpty()) {
            updateNotification("Configure laptop IP & token in app")
            updateStatusBroadcast("Not configured")
            return
        }

        runCatching { webSocket?.cancel() }
        webSocket = null
        connected = false

        val cleanHost = host.removePrefix("ws://").removePrefix("http://").trimEnd('/')
        val url = "ws://$cleanHost/ws?token=$token"
        updateNotification("Connecting to $cleanHost…")
        updateStatusBroadcast("Connecting…")

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) return
                connected = true
                reconnectDelayMs = 1500L
                val shizukuNote = if (shizukuBridge.isReady()) {
                    shizukuBridge.start()
                    "auto sync active"
                } else {
                    "start Shizuku for auto copy"
                }
                updateNotification("Connected ($shizukuNote)")
                updateStatusBroadcast("Connected ($shizukuNote)")
                ws.send(ClipProtocol.encodeHelloJson("pixel-7a"))
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                val clip = ClipProtocol.decodeClipJson(text) ?: return
                ioExecutor.execute { applyRemoteClip(clip) }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                connected = false
                if (!stopped) {
                    updateNotification("Disconnected — reconnecting…")
                    updateStatusBroadcast("Reconnecting…")
                    scheduleReconnect(reconnectDelayMs)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                connected = false
                Log.w(TAG, "WebSocket error: ${t.message}")
                if (!stopped) {
                    val msg = if (response?.code == 401) "Auth failed — check token" else "Offline — retrying…"
                    updateNotification(msg)
                    updateStatusBroadcast(msg)
                    scheduleReconnect(reconnectDelayMs)
                    reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(20_000L)
                }
            }
        })
    }

    private fun scheduleReconnect(delayMs: Long) {
        if (stopped) return
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun readAndSendLocalClipboard() {
        val ws = webSocket ?: return
        if (!connected) return

        val clipData = shizukuBridge.getPrimaryClip()
            ?: runCatching { clipboardManager.primaryClip }.getOrNull()
            ?: return
        if (clipData.itemCount == 0) return

        val item = clipData.getItemAt(0)
        val desc = clipData.description

        // 1) Check for image URI first (e.g., Chrome "Copy image" or Pixel screenshot "Copy").
        val uri = item.uri
        if (uri != null) {
            val mime = detectImageMime(desc, uri)
            if (mime != null) {
                val bytes = readUriBytes(uri)
                if (bytes != null && bytes.isNotEmpty() && bytes.size <= ClipProtocol.MAX_BYTES) {
                    sendImageBytes(mime, bytes)
                    return
                }
            }
        }

        // 2) Otherwise treat as plain text.
        val text = item.text?.toString()
            ?: runCatching { item.coerceToText(this)?.toString() }.getOrNull()
            ?: return
        if (text.isEmpty()) return

        val rawBytes = text.toByteArray(Charsets.UTF_8)
        if (rawBytes.size > ClipProtocol.MAX_BYTES) return

        val hash = ClipProtocol.computeHash("text/plain", rawBytes)
        if (hash == lastRemoteHash || hash == lastSentHash) return
        lastSentHash = hash

        val msg = ClipMessage(
            mime = "text/plain",
            hash = hash,
            data = text,
            ts = System.currentTimeMillis(),
        )
        ws.send(ClipProtocol.encodeClipJson(msg))
        Log.i(TAG, "Sent text (${rawBytes.size} bytes) -> Ubuntu")
    }

    private fun sendImageBytes(mime: String, bytes: ByteArray) {
        val ws = webSocket ?: return
        if (!connected || bytes.isEmpty() || bytes.size > ClipProtocol.MAX_BYTES) return

        val hash = ClipProtocol.computeHash(mime, bytes)
        if (hash == lastRemoteHash || hash == lastSentHash) return
        lastSentHash = hash

        val msg = ClipMessage(
            mime = mime,
            hash = hash,
            data = ClipProtocol.encodeBase64(bytes),
            ts = System.currentTimeMillis(),
        )
        ws.send(ClipProtocol.encodeClipJson(msg))
        Log.i(TAG, "Sent image ($mime, ${bytes.size} bytes) -> Ubuntu")
    }

    private fun detectImageMime(desc: android.content.ClipDescription, uri: Uri): String? {
        for (i in 0 until desc.mimeTypeCount) {
            val normalized = ClipProtocol.normalizeMime(desc.getMimeType(i))
            if (normalized != null && normalized.startsWith("image/")) {
                return normalized
            }
        }
        val resolved = runCatching { contentResolver.getType(uri) }.getOrNull()
        val normalized = ClipProtocol.normalizeMime(resolved)
        if (normalized != null && normalized.startsWith("image/")) {
            return normalized
        }
        val path = uri.toString().lowercase()
        return when {
            path.endsWith(".png") -> "image/png"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".webp") -> "image/webp"
            else -> null
        }
    }

    private fun readUriBytes(uri: Uri): ByteArray? {
        // Fast path: direct ContentResolver read.
        val direct = runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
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
        }.getOrNull()

        if (direct != null && direct.isNotEmpty()) return direct

        // Fallback: read protected app URI (e.g., Chrome/Screenshots) via Shizuku UID 2000 helper.
        return shizukuBridge.readProtectedUriBytes(uri.toString(), ClipProtocol.MAX_BYTES)
    }

    private fun applyRemoteClip(clip: ClipMessage) {
        if (clip.hash == lastRemoteHash) return
        lastRemoteHash = clip.hash
        lastSentHash = clip.hash

        if (clip.mime == "text/plain") {
            val data = ClipData.newPlainText("ClipSync", clip.data)
            setAndroidClipboard(data)
            Log.i(TAG, "Applied text from Ubuntu (${clip.data.length} chars)")
        } else if (clip.mime.startsWith("image/")) {
            val bytes = runCatching { ClipProtocol.decodeBase64(clip.data) }.getOrNull() ?: return
            if (bytes.isEmpty() || bytes.size > ClipProtocol.MAX_BYTES) return

            val ext = when (clip.mime) {
                "image/jpeg" -> "jpg"
                "image/webp" -> "webp"
                else -> "png"
            }
            val dir = File(cacheDir, "clipsync_images").apply { mkdirs() }
            // Keep cache tidy (max 3 recent images).
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(2)?.forEach { it.delete() }

            val file = File(dir, "clip_${clip.hash.take(12)}.$ext")
            file.writeBytes(bytes)

            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val data = ClipData.newUri(contentResolver, "ClipSync", uri)
            setAndroidClipboard(data)
            Log.i(TAG, "Applied image from Ubuntu (${clip.mime}, ${bytes.size} bytes)")
        }
    }

    private fun setAndroidClipboard(data: ClipData) {
        mainHandler.post {
            val ok = runCatching {
                clipboardManager.setPrimaryClip(data)
                true
            }.getOrDefault(false)
            if (!ok) {
                shizukuBridge.setPrimaryClip(data)
            }
        }
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "ClipSync Background Sync",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps clipboard synced with your Ubuntu laptop over Tailscale"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val sendNowIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ClipSyncService::class.java).setAction(ACTION_SEND_NOW),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("ClipSync")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, "Send now", sendNowIntent)
            .build()
    }

    private fun updateNotification(statusText: String) {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        mgr.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    private fun updateStatusBroadcast(statusText: String) {
        lastStatus = statusText
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).setPackage(packageName).putExtra("status", statusText))
    }

    companion object {
        private const val TAG = "ClipSyncService"
        private const val CHANNEL_ID = "clipsync_channel"
        private const val NOTIFICATION_ID = 7001

        const val PREFS_NAME = "clipsync_prefs"
        const val KEY_HOST = "host"
        const val KEY_TOKEN = "token"
        const val KEY_SYNC_SCREENSHOTS = "sync_screenshots"

        const val ACTION_RECONNECT = "dev.biloo.clipsync.RECONNECT"
        const val ACTION_SEND_NOW = "dev.biloo.clipsync.SEND_NOW"
        const val ACTION_STOP = "dev.biloo.clipsync.STOP"
        const val ACTION_STATUS_CHANGED = "dev.biloo.clipsync.STATUS_CHANGED"

        @Volatile
        var lastStatus: String = "Idle"
    }
}
