package dev.biloo.clipsync

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku

/**
 * Minimal single-screen setup UI: configure laptop Tailscale IP + token, grant Shizuku permission,
 * and start/stop the background sync service.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var hostInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var syncScreenshotsBox: CheckBox
    private lateinit var statusView: TextView
    private lateinit var shizukuView: TextView

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        refreshShizukuStatus()
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Shizuku granted — automatic sync ready!", Toast.LENGTH_SHORT).show()
            startSyncService(ClipSyncService.ACTION_RECONNECT)
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra("status") ?: return
            statusView.text = "Status: $status"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Allow quick one-command setup via `adb shell am start ... --es host ... --es token ...`.
        applyLaunchExtras(intent)

        val prefs = getSharedPreferences(ClipSyncService.PREFS_NAME, Context.MODE_PRIVATE)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val gap = (12 * resources.displayMetrics.density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }

        val title = TextView(this).apply {
            text = "ClipSync"
            textSize = 26f
        }
        statusView = TextView(this).apply {
            text = "Status: ${ClipSyncService.lastStatus}"
            textSize = 15f
            setPadding(0, gap / 2, 0, gap / 2)
        }
        shizukuView = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, gap)
        }

        val hostLabel = TextView(this).apply { text = "Ubuntu Tailscale IP:Port" }
        hostInput = EditText(this).apply {
            hint = "100.x.y.z:8765"
            setText(prefs.getString(ClipSyncService.KEY_HOST, "100.70.90.54:8765"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }

        val tokenLabel = TextView(this).apply {
            text = "Shared Token (from ~/.config/clipsync/config.json)"
            setPadding(0, gap, 0, 0)
        }
        tokenInput = EditText(this).apply {
            hint = "Paste 32-char token"
            setText(prefs.getString(ClipSyncService.KEY_TOKEN, ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }

        syncScreenshotsBox = CheckBox(this).apply {
            text = "Auto-sync new Pixel screenshots to laptop"
            isChecked = prefs.getBoolean(ClipSyncService.KEY_SYNC_SCREENSHOTS, true)
            setPadding(0, gap / 2, 0, gap / 2)
        }

        val shizukuBtn = Button(this).apply {
            text = "Grant Shizuku Permission"
            setOnClickListener { requestShizukuPermission() }
        }

        val startBtn = Button(this).apply {
            text = "Save & Start Sync"
            setOnClickListener {
                saveConfig()
                ensureRuntimePermissions()
                startSyncService(ClipSyncService.ACTION_RECONNECT)
                Toast.makeText(this@MainActivity, "Sync started", Toast.LENGTH_SHORT).show()
            }
        }

        val stopBtn = Button(this).apply {
            text = "Stop Sync"
            setOnClickListener {
                startService(Intent(this@MainActivity, ClipSyncService::class.java).setAction(ClipSyncService.ACTION_STOP))
            }
        }

        listOf(
            title,
            statusView,
            shizukuView,
            hostLabel,
            hostInput,
            tokenLabel,
            tokenInput,
            syncScreenshotsBox,
            shizukuBtn,
            startBtn,
            stopBtn,
        ).forEach {
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = gap / 2
            }
            container.addView(it, lp)
        }

        val scrollView = ScrollView(this).apply {
            fitsSystemWindows = true
            addView(container)
        }
        setContentView(scrollView)

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        refreshShizukuStatus()
        ensureRuntimePermissions()

        // If configured via adb extras, auto-start immediately.
        if (intent?.getBooleanExtra("autostart", false) == true) {
            startSyncService(ClipSyncService.ACTION_RECONNECT)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        applyLaunchExtras(intent)
        val prefs = getSharedPreferences(ClipSyncService.PREFS_NAME, Context.MODE_PRIVATE)
        hostInput.setText(prefs.getString(ClipSyncService.KEY_HOST, ""))
        tokenInput.setText(prefs.getString(ClipSyncService.KEY_TOKEN, ""))
        if (intent.getBooleanExtra("autostart", false)) {
            startSyncService(ClipSyncService.ACTION_RECONNECT)
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(ClipSyncService.ACTION_STATUS_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        refreshShizukuStatus()
        statusView.text = "Status: ${ClipSyncService.lastStatus}"
    }

    override fun onStop() {
        runCatching { unregisterReceiver(statusReceiver) }
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        super.onDestroy()
    }

    private fun applyLaunchExtras(intent: Intent?) {
        val host = intent?.getStringExtra("host")?.trim()
        val token = intent?.getStringExtra("token")?.trim()
        if (!host.isNullOrEmpty() || !token.isNullOrEmpty()) {
            val edit = getSharedPreferences(ClipSyncService.PREFS_NAME, Context.MODE_PRIVATE).edit()
            if (!host.isNullOrEmpty()) edit.putString(ClipSyncService.KEY_HOST, host)
            if (!token.isNullOrEmpty()) edit.putString(ClipSyncService.KEY_TOKEN, token)
            edit.apply()
        }
    }

    private fun saveConfig() {
        getSharedPreferences(ClipSyncService.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(ClipSyncService.KEY_HOST, hostInput.text.toString().trim())
            .putString(ClipSyncService.KEY_TOKEN, tokenInput.text.toString().trim())
            .putBoolean(ClipSyncService.KEY_SYNC_SCREENSHOTS, syncScreenshotsBox.isChecked)
            .apply()
    }

    private fun refreshShizukuStatus() {
        shizukuView.text = when {
            !Shizuku.pingBinder() -> "Shizuku: Not running (open Shizuku app and start it first)"
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED ->
                "Shizuku: Granted (automatic background copy active)"
            else -> "Shizuku: Running — tap Grant Shizuku Permission below"
        }
    }

    private fun requestShizukuPermission() {
        if (!Shizuku.pingBinder()) {
            Toast.makeText(this, "Open the Shizuku app and start it via Wireless Debugging first", Toast.LENGTH_LONG).show()
            refreshShizukuStatus()
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Shizuku permission already granted", Toast.LENGTH_SHORT).show()
            refreshShizukuStatus()
            return
        }
        Shizuku.requestPermission(1001)
    }

    private fun ensureRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 1002)
        }
    }

    private fun startSyncService(action: String) {
        val intent = Intent(this, ClipSyncService::class.java).setAction(action)
        ContextCompat.startForegroundService(this, intent)
    }
}
