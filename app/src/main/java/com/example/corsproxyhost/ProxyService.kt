package com.example.corsproxyhost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class ProxyService : Service() {

    /** [fwdPort] is null when the forward proxy is disabled. */
    private class Config(
        val port: Int,
        val secret: String,
        val allow: String,
        val dns: String,
        val fwdPort: Int?,
        val fwdUser: String,
        val fwdPass: String,
        /** Null when Tailscale publishing is disabled. */
        val tsHostname: String?,
        val tsAuthKey: String,
    )

    @Volatile
    private var activeConfig: Config? = null

    @Volatile
    private var foregroundUp = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var settings: AppSettings

    private var supervisor: Job? = null
    private var stopJob: Job? = null

    // Bumped on every start/stop request (main thread) so a late stop never undoes a newer start.
    @Volatile
    private var generation = 0

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var hot = false

    override fun onCreate() {
        super.onCreate()
        settings = AppSettings(this)
        createChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            settings.shouldRun = false
            stopProxy()
            return START_NOT_STICKY
        }

        val port = AppSettings.parsePort(settings.port) ?: 8080
        try {
            enterForeground(port)
        } catch (e: Exception) {
            ProxyHub.setState(ProxyState.Error("Cannot start foreground service: ${e.message}"))
            stopSelf()
            return START_NOT_STICKY
        }

        if (supervisor?.isActive == true) return START_STICKY

        val secret = settings.secret
        if (AppSettings.parsePort(settings.port) == null || !AppSettings.isValidSecret(secret)) {
            failAndStop("Invalid port or secret path in settings")
            return START_NOT_STICKY
        }

        var fwdPort: Int? = null
        if (settings.fwdEnabled) {
            if (!AppSettings.isValidUser(settings.fwdUser) || !AppSettings.isValidPassword(settings.fwdPass)) {
                failAndStop("Invalid forward proxy username or password in settings")
                return START_NOT_STICKY
            }
            fwdPort = AppSettings.parsePort(settings.fwdPort)
            if (fwdPort == null) {
                failAndStop("Invalid forward proxy port in settings")
                return START_NOT_STICKY
            }
            if (fwdPort == port) {
                failAndStop("Ports must differ")
                return START_NOT_STICKY
            }
        }

        var tsHostname: String? = null
        if (settings.tsEnabled) {
            if (!AppSettings.isValidTsHostname(settings.tsHostname) ||
                !AppSettings.isValidTsAuthKey(settings.tsAuthKey)
            ) {
                failAndStop("Invalid Tailscale hostname or auth key in settings")
                return START_NOT_STICKY
            }
            tsHostname = settings.tsHostname
        }

        val config = Config(
            port = port,
            secret = secret,
            allow = settings.allow.trim(),
            dns = AppSettings.normalizeDns(settings.dns),
            fwdPort = fwdPort,
            fwdUser = settings.fwdUser,
            fwdPass = settings.fwdPass,
            tsHostname = tsHostname,
            tsAuthKey = settings.tsAuthKey,
        )
        activeConfig = config

        settings.shouldRun = true
        generation++
        val pendingStop = stopJob
        stopJob = null
        hot = false
        acquireLocks()
        registerBatteryReceiver()
        ProxyHub.setState(ProxyState.Starting)
        supervisor = scope.launch {
            pendingStop?.join()
            supervise(config)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // Cancelling the scope makes supervise() run its finally block, which terminates the child.
        scope.cancel()
        unregisterBatteryReceiver()
        releaseLocks()
        foregroundUp = false
        activeConfig = null
        ProxyHub.setForward(ForwardStatus.Off)
        ProxyHub.setTailscale(TailscaleStatus.Off)
        if (ProxyHub.state.value !is ProxyState.Error) ProxyHub.setState(ProxyState.Stopped)
        super.onDestroy()
    }

    /** Shows [message] as the Error state and shuts the service down. */
    private fun failAndStop(message: String) {
        settings.shouldRun = false
        ProxyHub.appendLog("[app] $message")
        ProxyHub.setState(ProxyState.Error(message))
        ProxyHub.setForward(ForwardStatus.Off)
        ProxyHub.setTailscale(TailscaleStatus.Off)
        activeConfig = null
        unregisterBatteryReceiver()
        releaseLocks()
        foregroundUp = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun stopProxy() {
        val gen = ++generation
        val job = supervisor
        supervisor = null
        stopJob = scope.launch {
            job?.cancelAndJoin()
            if (gen != generation) return@launch
            releaseLocks()
            ProxyHub.setState(ProxyState.Stopped)
            ProxyHub.setForward(ForwardStatus.Off)
            ProxyHub.setTailscale(TailscaleStatus.Off)
            activeConfig = null
            foregroundUp = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        unregisterBatteryReceiver()
    }

    // region supervision

    private suspend fun supervise(config: Config) {
        val binary = File(applicationInfo.nativeLibraryDir, BINARY_NAME)
        if (!binary.exists()) {
            failAndStop("Proxy binary not found: ${binary.path}")
            return
        }

        var backoffSeconds = 2
        var first = true
        while (currentCoroutineContext().isActive) {
            ProxyHub.setState(if (first) ProxyState.Starting else ProxyState.Restarting)
            first = false

            val startedAt = SystemClock.elapsedRealtime()
            val outcome = try {
                runOnce(binary, config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The process could not even be launched; retrying will not help.
                failAndStop("Failed to start proxy: ${e.message}")
                return
            }

            if (SystemClock.elapsedRealtime() - startedAt >= STABLE_RUN_MS) backoffSeconds = 2
            ProxyHub.appendLog("[app] $outcome; restarting in ${backoffSeconds}s")
            ProxyHub.setState(ProxyState.Restarting)
            delay(backoffSeconds * 1000L)
            backoffSeconds = minOf(backoffSeconds * 2, MAX_BACKOFF_SECONDS)
        }
    }

    /** Runs the proxy once and returns how it ended. Throws if the process cannot be started. */
    private suspend fun runOnce(binary: File, config: Config): String {
        val builder = ProcessBuilder(binary.absolutePath)
            .redirectErrorStream(true)
            .directory(filesDir)
        val env = builder.environment()
        env["APP_MODE"] = "1"
        env["ADDR"] = "127.0.0.1:${config.port}"
        env["SECRET_PATH"] = config.secret
        if (config.allow.isNotEmpty()) env["ALLOW"] = config.allow
        env["DNS"] = config.dns
        if (config.fwdPort != null) {
            env["FWD_ADDR"] = "127.0.0.1:${config.fwdPort}"
            env["FWD_USER"] = config.fwdUser
            env["FWD_PASS"] = config.fwdPass
        }
        if (config.tsHostname != null) {
            env["TS_HOSTNAME"] = config.tsHostname
            env["TS_STATE_DIR"] = File(filesDir, "tailscale").absolutePath
            if (config.tsAuthKey.isNotEmpty()) env["TS_AUTHKEY"] = config.tsAuthKey
        }

        val process = builder.start()
        // Closing this stream makes the proxy exit, so it is kept open for as long as the proxy should run.
        val stdin = process.outputStream

        val alive = AtomicBoolean(true)
        setForward(if (config.fwdPort != null) ForwardStatus.Starting else ForwardStatus.Off)
        ProxyHub.setTailscale(if (config.tsHostname != null) TailscaleStatus.Starting else TailscaleStatus.Off)

        val reader = Thread({
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    val safe = mask(line, config)
                    ProxyHub.appendLog(safe)
                    if (alive.get()) {
                        watchForward(safe, config)
                        watchTailscale(safe, config)
                    }
                }
            } catch (ignored: IOException) {
                // Stream closed because the process ended.
            }
        }, "proxy-log")
        reader.isDaemon = true
        reader.start()

        ProxyHub.setState(ProxyState.Running)
        try {
            val code = runInterruptible { process.waitFor() }
            reader.join(1000)
            return "process exited with code $code"
        } finally {
            alive.set(false)
            setForward(ForwardStatus.Off)
            ProxyHub.setTailscale(TailscaleStatus.Off)
            withContext(NonCancellable) { terminate(process, stdin) }
        }
    }

    /** Reflects the forward proxy lines of the child's output in [ProxyHub.forward]. */
    private fun watchForward(line: String, config: Config) {
        val fwdPort = config.fwdPort ?: return
        when {
            line.contains("forward proxy listening on") -> setForward(ForwardStatus.Running)
            line.contains("forward proxy NOT started") ->
                setForward(ForwardStatus.Error("Not started: username and password are required"))
            line.contains("listen tcp 127.0.0.1:$fwdPort") ->
                setForward(ForwardStatus.Error("Cannot listen on port $fwdPort (already in use?)"))
        }
    }

    /** Reflects the tailscale lines of the child's output in [ProxyHub.tailscale]. */
    private fun watchTailscale(line: String, config: Config) {
        if (config.tsHostname == null) return
        // Only lines the Go side itself logs: "<date> <time> tailscale ...".
        val msg = TS_LINE.matchEntire(line)?.groupValues?.get(1) ?: return
        val status = when {
            msg.startsWith("tailscale funnel forward ready:") -> {
                val host = msg.substringAfter("ready:").trim().substringBefore(':')
                TailscaleStatus.Running(host, forward = true)
            }
            msg.startsWith("tailscale funnel ready:") -> {
                val host = msg.substringAfter("ready:").trim()
                val previous = ProxyHub.tailscale.value
                TailscaleStatus.Running(host, forward = previous is TailscaleStatus.Running && previous.forward)
            }
            msg.startsWith("tailscale error: forward proxy port") -> return
            msg.startsWith("tailscale error:") ->
                TailscaleStatus.Error(msg.substringAfter("tailscale error:").trim())
            msg.contains("go to: https://") ->
                TailscaleStatus.NeedsLogin("https://" + msg.substringAfter("go to: https://").trim())
            else -> return
        }
        ProxyHub.setTailscale(status)
    }

    private fun setForward(status: ForwardStatus) {
        if (ProxyHub.forward.value == status) return
        ProxyHub.setForward(status)
        refreshNotification()
    }

    private fun terminate(process: Process, stdin: OutputStream) {
        try {
            stdin.close()
        } catch (ignored: IOException) {
        }
        process.destroy()
        if (!waitForExit(process, 2000)) {
            if (Build.VERSION.SDK_INT >= 26) process.destroyForcibly() else process.destroy()
            waitForExit(process, 1000)
        }
    }

    private fun waitForExit(process: Process, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            try {
                process.exitValue()
                return true
            } catch (ignored: IllegalThreadStateException) {
                // Still running.
            }
            if (SystemClock.elapsedRealtime() >= deadline) return false
            try {
                Thread.sleep(50)
            } catch (ignored: InterruptedException) {
                return false
            }
        }
    }

    // Replaces the secret path with a masked form and the forward proxy password with asterisks.
    private fun mask(line: String, config: Config): String {
        var out = line
        if (config.secret.isNotEmpty()) {
            out = out.replace("/${config.secret}", "/****")
            if (config.secret.length >= 8) out = out.replace(config.secret, "****")
        }
        if (config.fwdPass.isNotEmpty()) out = out.replace(config.fwdPass, "****")
        if (config.tsAuthKey.length >= 8) out = out.replace(config.tsAuthKey, "****")
        return out
    }

    // endregion

    // region foreground, locks, battery

    private fun enterForeground(port: Int) {
        val notification = buildNotification(port)
        foregroundUp = true
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Re-posts the status notification, e.g. when the forward proxy becomes Running. */
    private fun refreshNotification() {
        val config = activeConfig ?: return
        if (!foregroundUp) return
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(config.port))
    }

    private fun buildNotification(port: Int): Notification {
        val fwdPort = activeConfig?.fwdPort
        val text = if (fwdPort != null && ProxyHub.forward.value == ForwardStatus.Running) {
            "Proxy running (CORS :$port, forward :$fwdPort)"
        } else {
            "Proxy running on 127.0.0.1:$port"
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ProxyService::class.java).setAction(ACTION_STOP), flags,
        )
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "Proxy status", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "Temperature alerts", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "corsproxyhost:proxy").apply {
                setReferenceCounted(false)
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "corsproxyhost:wifi").apply {
                setReferenceCounted(false)
            }
        }
        if (wakeLock?.isHeld != true) wakeLock?.acquire()
        if (wifiLock?.isHeld != true) wifiLock?.acquire()
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (ignored: RuntimeException) {
        }
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                onBattery(BatteryInfo.from(intent) ?: return)
            }
        }
        batteryReceiver = receiver
        registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    private fun unregisterBatteryReceiver() {
        val receiver = batteryReceiver ?: return
        batteryReceiver = null
        try {
            unregisterReceiver(receiver)
        } catch (ignored: IllegalArgumentException) {
        }
    }

    private fun onBattery(info: BatteryInfo) {
        val threshold = settings.tempThreshold
        if (!hot && info.tempC >= threshold) {
            hot = true
            notifyHot(info.tempC)
        } else if (hot && info.tempC <= threshold - HOT_HYSTERESIS_C) {
            hot = false
        }
    }

    private fun notifyHot(tempC: Float) {
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val text = String.format(Locale.US, "Phone is hot: %.1f \u00B0C", tempC)
        val notification = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(text)
            .setContentText("The proxy keeps running.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        getSystemService(NotificationManager::class.java).notify(ALERT_NOTIFICATION_ID, notification)
    }

    // endregion

    companion object {
        const val ACTION_START = "com.example.corsproxyhost.action.START"
        const val ACTION_STOP = "com.example.corsproxyhost.action.STOP"

        private const val BINARY_NAME = "libcorsproxy.so"
        private const val CHANNEL_STATUS = "proxy_status"
        private const val CHANNEL_ALERT = "temp_alert"
        private const val NOTIFICATION_ID = 1
        private const val ALERT_NOTIFICATION_ID = 2
        private const val STABLE_RUN_MS = 60_000L
        private const val MAX_BACKOFF_SECONDS = 60
        private const val HOT_HYSTERESIS_C = 3
        private val TS_LINE = Regex("^\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2} (tailscale.*)$")

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ProxyService::class.java).setAction(ACTION_START),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ProxyService::class.java).setAction(ACTION_STOP))
        }
    }
}
