package com.example.micinject

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import rikka.shizuku.Shizuku

class MainActivity : Activity() {

    private companion object {
        const val REQ_PERM = 1
        const val REQ_PICK = 2
        const val REQ_ADD = 3
        const val REQ_NOTIF = 4
    }

    private var svc: IMicService? = null
    private lateinit var logView: TextView
    private lateinit var soundsView: TextView
    private lateinit var loopBox: CheckBox
    private lateinit var notifView: TextView

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            svc = IMicService.Stub.asInterface(binder)
            log("Helper running as shell.")
        }
        override fun onServiceDisconnected(name: ComponentName) {
            svc = null
            log("Helper disconnected.")
        }
    }
    private val binderReceived = Shizuku.OnBinderReceivedListener { runOnUiThread { connect() } }
    private val binderDead = Shizuku.OnBinderDeadListener { svc = null; log("Shizuku stopped.") }
    private val permResult = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED) runOnUiThread { bind() } else log("Shizuku permission denied.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 48, 32, 32)
        }
        fun button(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text
            setOnClickListener { action() }
            root.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        button("1. Connect to Shizuku") { connect() }
        button("2. Add sounds to the notification") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "audio/*"
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }, REQ_ADD)
        }
        soundsView = TextView(this)
        root.addView(soundsView)
        button("Clear sound list") { SoundStore.clear(this); refreshList(); pokeService() }
        notifView = TextView(this)
        root.addView(notifView)
        button("Show notification (pop-up)") { ensureNotifications(); pokeService(show = true) }
        button("Notification settings") { openNotifSettings() }
        button("Hide notification") { stopService(Intent(this, SoundboardService::class.java)) }

        loopBox = CheckBox(this).apply {
            text = "Loop sounds"
            isChecked = SoundStore.loop(this@MainActivity)
            setOnCheckedChangeListener { _, checked -> SoundStore.setLoop(this@MainActivity, checked) }
            root.addView(this)
        }

        root.addView(TextView(this).apply { text = "\nManual controls" })
        button("Enable virtual mic (replaces real mic)") { bg { svc!!.enable() } }
        button("Pick one file & play") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*"
            }, REQ_PICK)
        }
        val pathBox = EditText(this).apply {
            hint = "/sdcard/Download/clip.mp3"
            setText("/sdcard/Download/")
            setSingleLine()
            root.addView(this)
        }
        button("Play from path above") {
            val path = pathBox.text.toString().trim()
            bg { svc!!.playPath(path, loopBox.isChecked) }
        }
        button("Stop") { bg { svc!!.stop(); "" } }
        root.addView(TextView(this).apply { text = "Volume" })
        root.addView(SeekBar(this).apply {
            max = 200; progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, u: Boolean) { svc?.setVolume(p / 100f) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        })
        button("Disable virtual mic (restore real mic)") { bg { svc!!.disable(); "" } }
        button("Diagnose firmware") {
            if (svc == null) log("Not connected. Tap Connect first.")
            else Thread {
                try { log(svc!!.diag()) } catch (t: Throwable) { log("Failed: $t") }
            }.start()
        }
        logView = TextView(this)
        root.addView(logView)
        setContentView(ScrollView(this).apply { addView(root) })

        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permResult)

        ensureNotifications()            // permission prompt (Android 13+) or a settings hint
        pokeService(show = true)         // the notification pops up as soon as the app starts
    }

    override fun onResume() {
        super.onResume()
        refreshList()
        updateNotifStatus()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permResult)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) {
            if (notifManager().areNotificationsEnabled()) {
                pokeService(show = true)
            } else {
                showSettingsDialog("Notifications are blocked, so the soundboard can't show. Turn them on in settings.")
            }
            updateNotifStatus()
        }
    }

    private fun pokeService(show: Boolean = false) {
        startForegroundService(
            Intent(this, SoundboardService::class.java)
                .setAction(if (show) SoundboardService.ACT_SHOW else SoundboardService.ACT_REFRESH)
        )
    }

    private fun notifManager() = getSystemService(NotificationManager::class.java)

    /** Asks for notification permission like any push app: system prompt on Android 13+, settings otherwise. */
    private fun ensureNotifications() {
        if (notifManager().areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        } else {
            showSettingsDialog("Notifications are turned off for MicInject. Turn them on so the soundboard can show.")
        }
    }

    private fun showSettingsDialog(message: String) {
        AlertDialog.Builder(this)
            .setTitle("Turn on notifications")
            .setMessage(message)
            .setPositiveButton("Open settings") { _, _ -> openNotifSettings() }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun openNotifSettings() {
        val ch = notifManager().getNotificationChannel(SoundboardService.CHANNEL)
        val i = if (ch != null) {
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_CHANNEL_ID, SoundboardService.CHANNEL)
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        }
        startActivity(i.putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    private fun updateNotifStatus() {
        val nm = notifManager()
        val ch = nm.getNotificationChannel(SoundboardService.CHANNEL)
        notifView.text = when {
            !nm.areNotificationsEnabled() -> "Notifications: OFF – tap Notification settings"
            ch != null && ch.importance < NotificationManager.IMPORTANCE_HIGH ->
                "Notifications: on, but the pop-up banner is off – set the channel to Urgent in Notification settings"
            else -> "Notifications: on · pop-up banner: on"
        }
    }

    private fun refreshList() {
        val s = SoundStore.load(this)
        soundsView.text =
            if (s.isEmpty()) "Sound list is empty."
            else "Sounds in the notification (${s.size}):\n" +
                s.mapIndexed { i, x -> "${i + 1}. ${x.name}" }.joinToString("\n")
    }

    private fun displayName(uri: Uri): String {
        var n: String? = null
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) n = c.getString(0)
        }
        return (n ?: uri.lastPathSegment ?: "sound").substringBeforeLast('.')
    }

    private fun connect() {
        if (!Shizuku.pingBinder()) {
            log("Shizuku isn't running. Open Shizuku, choose \"Start via Wireless debugging\", then come back.")
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(REQ_PERM)
            return
        }
        bind()
    }

    private fun bind() {
        Shizuku.bindUserService(Helper.args(this), conn)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            REQ_PICK -> {
                val uri = data.data ?: return
                bg {
                    contentResolver.openFileDescriptor(uri, "r")?.use { svc!!.play(it, loopBox.isChecked) }
                        ?: "Can't open file"
                }
            }
            REQ_ADD -> {
                val uris = mutableListOf<Uri>()
                data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                for (u in uris) {
                    try {
                        contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    } catch (_: Throwable) {}
                    SoundStore.add(this, u, displayName(u))
                }
                refreshList()
                pokeService()
                log("Added ${uris.size} sound(s).")
            }
        }
    }

    /** Runs a helper call off the UI thread and logs any error string / exception. */
    private fun bg(block: () -> String) {
        if (svc == null) { log("Not connected. Tap Connect first."); return }
        Thread {
            try {
                val r = block()
                log(if (r.isEmpty()) "OK" else "Error: $r")
            } catch (t: Throwable) { log("Failed: $t") }
        }.start()
    }

    private fun log(s: String) = runOnUiThread { logView.append(s + "\n") }
}
