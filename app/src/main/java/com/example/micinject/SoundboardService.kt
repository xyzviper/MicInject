package com.example.micinject

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.widget.RemoteViews
import rikka.shizuku.Shizuku
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Foreground service that owns the soundboard notification. Tapping a sound button in the
 * notification plays it through the virtual mic; Stop, Prev and Next are buttons too.
 */
class SoundboardService : Service() {

    companion object {
        const val CHANNEL = "board_push"   // new id: the old quiet channel can't be upgraded in place
        const val OLD_CHANNEL = "board"
        const val NOTIF_ID = 1
        const val ACT_REFRESH = "com.example.micinject.REFRESH"
        const val ACT_PLAY = "com.example.micinject.PLAY"
        const val ACT_STOP = "com.example.micinject.STOP"
        const val ACT_NEXT = "com.example.micinject.NEXT"
        const val ACT_PREV = "com.example.micinject.PREV"
        const val ACT_SHOW = "com.example.micinject.SHOW"          // re-post with a pop-up banner
        const val ACT_RESTORE = "com.example.micinject.RESTORE"    // fired when the notification is swiped away
        const val EXTRA_INDEX = "index"
        const val SLOTS = 6
    }

    @Volatile private var helper: IMicService? = null
    @Volatile private var binding = false
    @Volatile private var page = 0
    @Volatile private var status = "Starting…"
    @Volatile private var nowPlaying: String? = null
    @Volatile private var alertNext = false   // true = the next post pops up as a banner
    @Volatile private var pollToken = 0
    private val main = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val pre: ExecutorService = Executors.newSingleThreadExecutor()   // preloading never blocks a tap
    private val preloaded: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, b: IBinder) {
            helper = IMicService.Stub.asInterface(b)
            setStatus("Enabling virtual mic…")
            io.execute {
                val e = try { helper?.enable().orEmpty() } catch (t: Throwable) { t.toString() }
                setStatus(
                    if (e.isEmpty()) "Ready – tap a sound"
                    else "Mic error: " + e.lineSequence().first().take(90)
                )
                if (e.isEmpty()) preloadAll()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            helper = null
            binding = false
            nowPlaying = null
            preloaded.clear()
            setStatus("Helper disconnected")
        }
    }

    private val onBinder = Shizuku.OnBinderReceivedListener { main.post { connect() } }
    private val onDead = Shizuku.OnBinderDeadListener {
        helper = null
        binding = false
        nowPlaying = null
        preloaded.clear()
        setStatus("Shizuku stopped – restart it")
    }
    private val onPerm = Shizuku.OnRequestPermissionResultListener { _, r ->
        main.post {
            if (r == PackageManager.PERMISSION_GRANTED) connect() else setStatus("Shizuku permission denied")
        }
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel(OLD_CHANNEL)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Soundboard", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Soundboard controls with a pop-up banner"
                setSound(null, null)            // banner without any sound
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
        startForeground(NOTIF_ID, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        Shizuku.addBinderReceivedListenerSticky(onBinder)
        Shizuku.addBinderDeadListener(onDead)
        Shizuku.addRequestPermissionResultListener(onPerm)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val idx = intent?.getIntExtra(EXTRA_INDEX, -1) ?: -1
        val pages = pageCount(SoundStore.load(this).size)
        when (action) {
            ACT_PLAY -> playIndex(idx)
            ACT_STOP -> stopPlayback()
            ACT_NEXT -> { page = (page + 1) % pages; refresh() }
            ACT_PREV -> { page = (page - 1 + pages) % pages; refresh() }
            ACT_SHOW -> { alertNext = true; refresh(); connect(); preloadAll() }
            ACT_RESTORE -> refresh()        // user swiped it away: put it back
            else -> { connect(); refresh(); preloadAll() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        pollToken++
        Shizuku.removeBinderReceivedListener(onBinder)
        Shizuku.removeBinderDeadListener(onDead)
        Shizuku.removeRequestPermissionResultListener(onPerm)
        try { Shizuku.unbindUserService(Helper.args(this), conn, false) } catch (_: Throwable) {}
        io.shutdownNow()
        pre.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ helper link

    private fun connect() {
        if (helper != null || binding) return
        if (!Shizuku.pingBinder()) { setStatus("Shizuku isn't running – start it first"); return }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            setStatus("Open the app and allow Shizuku"); return
        }
        binding = true
        Shizuku.bindUserService(Helper.args(this), conn)
    }

    private fun playIndex(i: Int) {
        val s = SoundStore.load(this).getOrNull(i) ?: return
        val h = helper
        if (h == null) { connect(); setStatus("Connecting… tap again in a moment"); return }
        val token = ++pollToken
        nowPlaying = s.name
        refresh()
        io.execute {
            try {
                val key = s.uri.toString()
                val loop = SoundStore.loop(this)

                fun openAndPlay(): String =
                    contentResolver.openFileDescriptor(s.uri, "r")?.use { h.playKeyed(key, it, loop) }
                        ?: "Can't open the file"

                var err = ""
                // Fast path: one call, audio already decoded inside the helper
                if (!h.playCached(key, loop)) {
                    err = openAndPlay()
                    if (err == "Virtual mic not enabled") {
                        val e = h.enable()
                        err = if (e.isNotEmpty()) "Mic error: " + e.lineSequence().first().take(90) else openAndPlay()
                    }
                }
                if (err.isNotEmpty()) {
                    nowPlaying = null
                    setStatus("Error: " + err.take(90))
                } else {
                    setStatus("Playing")
                    poll(token)
                    preloadAll()
                }
            } catch (t: Throwable) {
                nowPlaying = null
                setStatus("Failed: " + t.toString().take(90))
            }
        }
    }

    /** Decodes every sound in the list inside the helper, so tapping one starts with no delay. */
    private fun preloadAll() {
        val h = helper ?: return
        val sounds = SoundStore.load(this)
        pre.execute {
            for (s in sounds) {
                val key = s.uri.toString()
                if (key in preloaded) continue
                try {
                    val r = contentResolver.openFileDescriptor(s.uri, "r")?.use { h.preload(key, it) } ?: continue
                    if (r.isEmpty()) preloaded.add(key)
                } catch (_: Throwable) {}
            }
        }
    }

    private fun stopPlayback() {
        pollToken++
        nowPlaying = null
        setStatus("Stopping…")
        io.execute {
            try { helper?.stop() } catch (_: Throwable) {}
            setStatus("Stopped – tap a sound")
        }
    }

    /** Checks once a second whether the helper is still playing, so the notification resets itself. */
    private fun poll(token: Int) {
        main.postDelayed({
            if (token != pollToken) return@postDelayed
            io.execute {
                val still = try { helper?.isPlaying() ?: false } catch (_: Throwable) { false }
                if (token != pollToken) return@execute
                if (still) poll(token) else { nowPlaying = null; setStatus("Ready – tap a sound") }
            }
        }, 1000)
    }

    // ------------------------------------------------------------ notification

    private fun setStatus(s: String) { status = s; refresh() }

    private fun refresh() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build())
        } catch (_: Throwable) {}
    }

    private fun pageCount(n: Int) = maxOf(1, (n + SLOTS - 1) / SLOTS)

    private fun pi(action: String, req: Int, index: Int = -1): PendingIntent {
        val i = Intent(this, SoundboardService::class.java).setAction(action).putExtra(EXTRA_INDEX, index)
        return PendingIntent.getService(this, req, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun build(): Notification {
        val sounds = SoundStore.load(this)
        val pages = pageCount(sounds.size)
        if (page >= pages) page = pages - 1
        if (page < 0) page = 0
        val playing = nowPlaying
        val titleText = if (playing != null) "▶ $playing" else "MicInject soundboard"
        val statusText =
            if (sounds.isEmpty()) "No sounds yet – open the app, tap Add sounds"
            else "Page ${page + 1}/$pages · $status"

        val slotIds = intArrayOf(R.id.s0, R.id.s1, R.id.s2, R.id.s3, R.id.s4, R.id.s5)
        val rowIds = intArrayOf(R.id.r0, R.id.r1, R.id.r2)

        val big = RemoteViews(packageName, R.layout.notif_board)
        big.setTextViewText(R.id.title, titleText)
        big.setTextViewText(R.id.status, statusText)
        for (slot in 0 until SLOTS) {
            val idx = page * SLOTS + slot
            if (idx < sounds.size) {
                val name = sounds[idx].name
                big.setViewVisibility(slotIds[slot], View.VISIBLE)
                big.setTextViewText(slotIds[slot], (if (name == playing) "▶ " else "") + name)
                big.setOnClickPendingIntent(slotIds[slot], pi(ACT_PLAY, slot, idx))
            } else {
                big.setViewVisibility(slotIds[slot], View.INVISIBLE)
            }
        }
        for (r in 0 until 3) {
            big.setViewVisibility(rowIds[r], if (page * SLOTS + r * 2 < sounds.size) View.VISIBLE else View.GONE)
        }
        big.setOnClickPendingIntent(R.id.stop, pi(ACT_STOP, 10))
        big.setOnClickPendingIntent(R.id.next, pi(ACT_NEXT, 11))
        big.setOnClickPendingIntent(R.id.prev, pi(ACT_PREV, 12))

        val small = RemoteViews(packageName, R.layout.notif_small)
        small.setTextViewText(R.id.title, titleText)
        small.setTextViewText(R.id.status, statusText)
        small.setOnClickPendingIntent(R.id.stop, pi(ACT_STOP, 10))

        val open = PendingIntent.getActivity(
            this, 20, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )

        val alert = alertNext
        alertNext = false
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(small)
            .setCustomBigContentView(big)
            .setContentIntent(open)
            .setDeleteIntent(pi(ACT_RESTORE, 13))
            .setOngoing(true)
            .setOnlyAlertOnce(!alert)       // banner only when we ask for it, never on status updates
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return b.build()
    }
}
