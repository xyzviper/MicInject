package com.example.micinject

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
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
    }

    private var svc: IMicService? = null
    private lateinit var logView: TextView
    private lateinit var loopBox: CheckBox

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            svc = IMicService.Stub.asInterface(binder)
            log("Helper running as shell. Tap \"Enable virtual mic\".")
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
        button("2. Enable virtual mic (replaces real mic)") { bg { svc!!.enable() } }
        loopBox = CheckBox(this).apply { text = "Loop"; root.addView(this) }
        button("3. Pick audio file & play") {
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
        button("3b. Play from path above") {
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
        logView = TextView(this)
        root.addView(ScrollView(this).apply { addView(logView) })
        setContentView(root)

        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permResult)
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permResult)
        super.onDestroy()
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
        val args = Shizuku.UserServiceArgs(ComponentName(packageName, MicService::class.java.name))
            .processNameSuffix("mic")
            .daemon(false)
            .version(10)
        Shizuku.bindUserService(args, conn)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri = data?.data ?: return
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        bg {
            val pfd = contentResolver.openFileDescriptor(uri, "r") ?: return@bg "Can't open file"
            pfd.use { svc!!.play(it, loopBox.isChecked) }
        }
    }

    /** Runs a service call off the UI thread and logs any error string / exception. */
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
