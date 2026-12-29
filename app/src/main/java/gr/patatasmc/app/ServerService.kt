package gr.patatasmc.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlin.concurrent.thread

/**
 * Keeps the server alive while the app is in the background, with a visible
 * notification and a Stop action. Android may still kill it under memory
 * pressure or aggressive battery savers — the UI asks for a battery
 * optimisation exemption, and docs/TESTING.md covers OEM quirks.
 */
class ServerService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    /** Held/released exactly with [wakeLock]: PARTIAL_WAKE_LOCK keeps
     *  the CPU awake but the Wi-Fi radio can still doze (DTIM/power
     *  save, notably Huawei/Honor), stalling the Playit tunnel and
     *  LAN joins screen-off while TPS looks fine. */
    private var wifiLockHighPerf: WifiManager.WifiLock? = null
    private var wifiLockLowLatency: WifiManager.WifiLock? = null
    /** True while this service must keep the CPU awake: preparing,
     *  starting, running, stopping (world save), auto-sleep wake
     *  listener, or Playit-only claim. Cleared only on explicit
     *  Stop / failure / service destroy, which release the lock. */
    @Volatile private var wakeLockWanted: Boolean = false
    private val wakeHandler = Handler(Looper.getMainLooper())
    private val wakeRenewal = object : Runnable {
        override fun run() {
            if (!wakeLockWanted) return
            // Re-acquire (non-reference-counted) resets the 12h
            // timeout, so a server/sleeping listener left for days
            // never silently loses the lock at the 12h mark, while
            // the timeout still bounds any leak if this process is
            // wedged. Renewal runs every 6h, well inside 12h.
            acquireWakeLock(renewal = true)
            wakeHandler.postDelayed(this, WAKE_RENEW_MS)
        }
    }
    @Volatile private var sawActive: Boolean = false
    @Volatile private var lastTrimSaveMs: Long = 0L
    @Volatile private var playitOnly: Boolean = false
    /** Explicit Stop (button/notification): service must end once
     *  the engine reports STOPPED, even if a Playit claim was
     *  pending -- the old claim keep-alive made Stop look broken
     *  (0.2.0 phone: Stopping… forever, agent/service stayed). */
    @Volatile private var explicitStop: Boolean = false
    private val stateListener: (ServerEngine.State) -> Unit = { state ->
        updateNotification()
        if (state.phase == ServerEngine.Phase.PREPARING ||
            state.phase == ServerEngine.Phase.STARTING ||
            state.phase == ServerEngine.Phase.RUNNING ||
            state.phase == ServerEngine.Phase.STOPPING) sawActive = true
        // addListener replays current state immediately; a STOPPED replay
        // before the start thread runs must not stop the fresh service.
        // 0.1.10: never stop while a Playit claim is pending -- the
        // user is in Chrome finishing the claim, and if Android kills
        // this process the agent dies and the page shows offline.
        // Playit-only mode likewise stays until explicit Stop.
        if (state.claimPending || playitOnly) sawActive = true
        // FAILED always ends the service (unless Playit-only claim):
        // a pending claim behind a failed server used to keep the
        // service/agent looping forever. Connect free restarts claim.
        if (sawActive && !state.sleeping &&
            (explicitStop || !playitOnly) &&
            (state.phase == ServerEngine.Phase.STOPPED ||
            state.phase == ServerEngine.Phase.FAILED) &&
            (state.phase == ServerEngine.Phase.FAILED ||
                explicitStop || !state.claimPending)) {
            releaseWakeLock("server ${state.phase.name.lowercase()}")
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Keep the service (and wake lock) until the world has
                // saved and the engine reports STOPPED; the listener
                // then stops the service. Stopping self immediately
                // could let Android kill the saving server. An
                // explicit Stop also kills the Playit agent (even
                // with a claim pending) and a second Stop press
                // force-kills -- see ServerEngine.stop().
                explicitStop = true
                playitOnly = false
                ServerEngine.stop()
                if (ServerEngine.state.phase == ServerEngine.Phase.STOPPED ||
                    ServerEngine.state.phase == ServerEngine.Phase.FAILED) {
                    releaseWakeLock("explicit stop")
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_PLAYIT -> {
                explicitStop = false
                // Connect free without starting Minecraft: foreground
                // service + wake lock keep playitd alive while the
                // claim page is open in the browser.
                playitOnly = true
                sawActive = true
                startForeground(NOTIFICATION_ID, buildNotification("Playit agent online — finish the claim in your browser"))
                acquireWakeLock()
                ServerEngine.removeListener(stateListener)
                ServerEngine.addListener(stateListener)
                ServerEngine.ensurePlayit(this)
                updateNotification()
                return START_NOT_STICKY
            }
            else -> {
                explicitStop = false
                playitOnly = false
                startForeground(NOTIFICATION_ID, buildNotification("Starting server…"))
                acquireWakeLock()
                ServerEngine.removeListener(stateListener)
                ServerEngine.addListener(stateListener)
                val config = pendingConfig ?: Prefs.load(this)
                pendingConfig = null
                thread(name = "server-start") {
                    ServerEngine.start(this, config)
                    updateNotification()
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android memory pressure: the JVM is a child process, so the
     *  low-memory killer can take it (and unsaved chunks) with no
     *  shutdown hook. At RUNNING_CRITICAL+ ask the running server
     *  to flush the world now, throttled to once per 5 min so trim
     *  storms do not spam save-all. Lower levels only log. Never
     *  throws: sendCommand fails if stdin already closed. */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
        ServerEngine.log("[PatatasMC] Memory trim level=$level " +
            "(phase=${ServerEngine.state.phase}).")
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) return
        if (ServerEngine.state.phase != ServerEngine.Phase.RUNNING) return
        val now = System.currentTimeMillis()
        if (now - lastTrimSaveMs < 5 * 60_000L) return
        lastTrimSaveMs = now
        try {
            ServerEngine.sendCommand("save-all flush")
            ServerEngine.log("[PatatasMC] Critical memory trim: " +
                "requested save-all flush before Android may kill " +
                "the server process.")
        } catch (e: Exception) {
            ServerEngine.log("[PatatasMC] Trim save failed " +
                "(${e.message}); server may already be stopping.")
        }
    }

    override fun onDestroy() {
        ServerEngine.removeListener(stateListener)
        releaseWakeLock("service destroyed")
        super.onDestroy()
    }

    /** PARTIAL_WAKE_LOCK (CPU on, screen may turn off), permission
     *  WAKE_LOCK in the manifest. Acquired in onStartCommand before
     *  the engine thread starts (preparing/downloads included) and
     *  for Playit-only mode; kept through running, stopping/world
     *  save and the auto-sleep wake listener (the state listener
     *  never stops the service while sleeping); renewed every 6h
     *  against a 12h timeout; released on explicit Stop, failure
     *  and onDestroy. Android also drops it if the process dies,
     *  so it cannot leak past the service lifetime. */
    private fun acquireWakeLock(renewal: Boolean = false) {
        wakeLockWanted = true
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = wakeLock ?: pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "PatatasMC:server")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        lock.acquire(WAKE_TIMEOUT_MS)
        acquireWifiLock()
        if (!renewal) {
            wakeHandler.removeCallbacks(wakeRenewal)
            wakeHandler.postDelayed(wakeRenewal, WAKE_RENEW_MS)
            ServerEngine.log("[PatatasMC] Wake lock acquired " +
                "(PARTIAL_WAKE_LOCK, held=${lock.isHeld}, " +
                "renewed every 6h, 12h timeout): CPU stays awake " +
                "with the screen off while preparing/running/sleeping.")
        }
    }

    private fun releaseWakeLock(reason: String) {
        wakeLockWanted = false
        wakeHandler.removeCallbacks(wakeRenewal)
        releaseWifiLock(reason)
        val lock = wakeLock ?: return
        if (lock.isHeld) {
            lock.release()
            ServerEngine.log("[PatatasMC] Wake lock released ($reason).")
        }
        wakeLock = null
    }

    /** WifiLock has no timeout API, so both locks are held for the
     *  whole wake-lock lifetime and re-checked on the 6h renewal.
     *  Two modes on purpose: LOW_LATENCY (API 29+) is documented
     *  active only screen-on + app foreground, which is NOT the
     *  screen-off server case; HIGH_PERF is the one active with
     *  the screen off / in background (deprecated API 34, where
     *  the system converts it to a low-latency request -- on the
     *  API 29 Huawei test phone it still holds as-is). Holding
     *  both covers foreground latency and screen-off reachability.
     *  Failure (no Wi-Fi hardware, OEM quirk) must never take the
     *  server down: log and continue on the wake lock alone.
     *  Needs CHANGE_WIFI_STATE (+ WAKE_LOCK, already present). */
    private fun acquireWifiLock() {
        // Each lock is acquired independently: one mode failing
        // (OEM quirk) must neither block the other nor log
        // "wake lock only" while a lock is actually held.
        val wm = try {
            applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
        } catch (e: Exception) {
            ServerEngine.log("[PatatasMC] WifiLock failed " +
                "(${e.message}); continuing on wake lock only.")
            return
        }
        var acquired = false
        try {
            @Suppress("DEPRECATION")
            val highPerf = wifiLockHighPerf ?: wm.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PatatasMC:server")
                .apply { setReferenceCounted(false) }
                .also { wifiLockHighPerf = it }
            if (!highPerf.isHeld) { highPerf.acquire(); acquired = true }
        } catch (e: Exception) {
            ServerEngine.log("[PatatasMC] WifiLock highPerf failed " +
                "(${e.message}); lowLatency held=" +
                "${wifiLockLowLatency?.isHeld == true}, " +
                "continuing on wake lock" +
                (if (wifiLockLowLatency?.isHeld == true)
                    " + lowLatency WifiLock." else " only."))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val lowLatency = wifiLockLowLatency ?: wm.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "PatatasMC:server-low-latency")
                    .apply { setReferenceCounted(false) }
                    .also { wifiLockLowLatency = it }
                if (!lowLatency.isHeld) {
                    lowLatency.acquire(); acquired = true
                }
            } catch (e: Exception) {
                ServerEngine.log("[PatatasMC] WifiLock lowLatency " +
                    "failed (${e.message}); highPerf held=" +
                    "${wifiLockHighPerf?.isHeld == true}, " +
                    "continuing on wake lock" +
                    (if (wifiLockHighPerf?.isHeld == true)
                        " + highPerf WifiLock." else " only."))
            }
        }
        if (acquired) ServerEngine.log(
            "[PatatasMC] WifiLock acquired " +
            "(highPerf held=${wifiLockHighPerf?.isHeld == true}" +
            (wifiLockLowLatency?.let { ", lowLatency held=${it.isHeld}" }
                ?: "") +
            "): Wi-Fi stays awake with the screen off " +
            "for Playit/LAN.")
    }

    private fun releaseWifiLock(reason: String) {
        var released = false
        for (lock in listOf(wifiLockHighPerf, wifiLockLowLatency)) {
            try {
                if (lock != null && lock.isHeld) {
                    lock.release(); released = true
                }
            } catch (_: Exception) {}
        }
        wifiLockHighPerf = null
        wifiLockLowLatency = null
        if (released) ServerEngine.log(
            "[PatatasMC] WifiLock released ($reason).")
    }

    private fun updateNotification() {
        val text = when {
            ServerEngine.state.phase == ServerEngine.Phase.FAILED && !playitOnly ->
                "Failed: ${ServerEngine.state.error ?: "see app"}"
            ServerEngine.state.claimPending ->
                "Playit claim waiting — agent online, finish in browser"
            playitOnly && ServerEngine.state.playitOnline ->
                "Playit agent online"
            ServerEngine.state.sleeping ->
                "Sleeping — join the address to wake it"
            else -> when (ServerEngine.state.phase) {
            ServerEngine.Phase.RUNNING ->
                "Running · ${ServerEngine.state.address ?: "starting…"}"
            ServerEngine.Phase.FAILED ->
                "Failed: ${ServerEngine.state.error ?: "see app"}"
            else -> "Server ${ServerEngine.state.phase.name.lowercase()}"
            }
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Minecraft server", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("PatatasMC server")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val WAKE_TIMEOUT_MS = 12 * 60 * 60 * 1000L
        private const val WAKE_RENEW_MS = 6 * 60 * 60 * 1000L
        private const val CHANNEL_ID = "server"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "gr.patatasmc.app.STOP"
        const val ACTION_PLAYIT = "gr.patatasmc.app.PLAYIT"
        /** One-shot config from the UI (Easy automatic values must not
         *  overwrite saved Advanced settings in prefs). */
        @Volatile var pendingConfig: ServerConfig? = null

        fun start(context: Context) = launch(context, null)

        /** Keep the Playit agent online for the claim page, with or
         *  without the Minecraft server running. */
        fun startPlayit(context: Context) = launch(context, ACTION_PLAYIT)

        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, ServerService::class.java).setAction(ACTION_STOP))
            } catch (_: Exception) {}
        }

        private fun launch(context: Context, action: String?) {
            val intent = Intent(context, ServerService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
