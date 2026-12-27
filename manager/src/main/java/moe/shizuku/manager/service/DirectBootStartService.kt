package moe.shizuku.manager.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.AdbPortHistory
import moe.shizuku.manager.adb.AdbPortRange
import moe.shizuku.manager.adb.AdbPortScanner
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.adb.WirelessDebuggingDiscovery
import moe.shizuku.manager.adb.WirelessDebuggingDiscovery.Attempt as WirelessAttempt
import moe.shizuku.manager.adb.WirelessDebuggingPrompt
import kotlinx.coroutines.async
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.BootLog
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.shizuku.Shizuku

/**
 * Direct-boot-aware foreground service that starts the Shizuku server at boot, in both phases:
 * before first unlock (LOCKED_BOOT_COMPLETED) and after it (BOOT_COMPLETED).
 *
 * It does not use WorkManager, because WorkManager/JobScheduler do not dispatch before first
 * unlock. If an attempt fails after unlock, it hands over to the normal AdbStartWorker path
 * (ShizukuReceiverStarter), which has the retry logic and the "Attempt now" notification.
 *
 * Flow:
 *   0. After unlock: is the server already running? How long that check waits depends on
 *      whether a start command was already sent earlier in this boot (per-boot marker).
 *   1. ROOT launch mode -> start via su. Works in either phase where root is available.
 *   2. ADB launch mode:
 *        a. fixed TCP port (TCP mode)   -> loopback connect, no Wi-Fi / mDNS needed.
 *        b. wireless debugging (TLS)    -> wait for Wi-Fi, switch adb_wifi_enabled on and watch
 *                                          it: if Android switches it straight back off, the
 *                                          attempt was refused and is retried shortly; if it stays
 *                                          on, the port is taken from mDNS or from the
 *                                          service.adb.tls.port property, whichever comes first.
 *   3. Before unlock: once the start command is sent, wait briefly for the binder and log whether
 *      it arrived. After unlock: wait for the binder.
 *
 * Every step is logged via [BootLog] to a device-encrypted file, see BootLog for how to read it.
 *
 * NOTE (Wi-Fi timing, from Dimlos):
 *   AdbDebuggingManager evaluates "adb_wifi_enabled" ONCE, at the moment the setting changes.
 *   If the device is not connected to a (trusted) Wi-Fi network at that instant, it logs
 *   "Not connected to any wireless network. Not enabling adbwifi.", writes adb_wifi_enabled
 *   back to 0 and never retries by itself. Early in a locked boot Wi-Fi is usually not up yet,
 *   so we wait for Wi-Fi and re-trigger the setting until it is accepted.
 *
 * NOTE (no double start):
 *   - After unlock, a run first checks Shizuku.pingBinder() and skips the start if the
 *     locked-boot run already brought the server up (from Dimlos).
 *   - If a run is still in progress when the next boot broadcast arrives (e.g. still waiting
 *     for Wi-Fi when the user unlocks), the new request is ignored and the running attempt
 *     simply continues.
 */
class DirectBootStartService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private var runJob: Job? = null

    /** What the user did with "Allow wireless debugging on this network?". */
    private enum class Decision { ALLOWED, DENIED, NO_ANSWER }

    /** Wireless debugging wasn't allowed on this network: stop, don't hand off, don't re-ask. */
    private class NotAllowedException(val denied: Boolean) :
        Exception(if (denied) "wireless debugging denied on this network" else "wireless debugging not allowed (no answer)")

    companion object {
        private const val CHANNEL_ID = "BootStart"
        private const val NOTIFICATION_ID = 1449

        private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"

        // How long to wait for Wi-Fi to come up before the first attempt (locked boot can be slow).
        private const val WIFI_WAIT_MS = 90_000L

        // Total time we keep re-triggering wireless debugging after Wi-Fi is up.
        private const val WIRELESS_BUDGET_MS = 120_000L

        // Pause before retrying after Android refused to enable wireless debugging. Short at
        // first (Wi-Fi info usually becomes available within a second or two), longer later.
        private const val REFUSED_RETRY_SHORT_MS = 1_000L
        private const val REFUSED_RETRY_LONG_MS = 3_000L
        private const val REFUSED_SHORT_RETRIES = 5

        // How long to look for the port while the switch stays on. Accepted attempts find the
        // port within ~1-2s, so the first window is short; if nothing answers (very early in
        // boot the framework or mDNS may not be ready yet) each further window is 2s longer,
        // up to the old 15s.
        private const val DISCOVER_TIMEOUT_FIRST_MS = 4_000L
        private const val DISCOVER_TIMEOUT_STEP_MS = 2_000L
        private const val DISCOVER_TIMEOUT_MAX_MS = 15_000L

        // After unlock, how long to wait for the binder of an already-running server to arrive
        // before concluding that no server is running. (The binder is delivered via the
        // ShizukuProvider; in Dimlos's measurements it arrived <1s after unlock and this service
        // starts ~4s after unlock.) Only used if a start was sent earlier in this boot.
        private const val ALREADY_RUNNING_WAIT_MS = 6_000L

        // Quick check when no start was sent earlier in this boot (e.g. started manually).
        private const val QUICK_RUNNING_CHECK_MS = 500L

        // Before unlock, how long to wait for the binder after sending the start command.
        private const val LOCKED_CONFIRM_MS = 5_000L

        // Per-boot marker in device-encrypted storage.
        private const val MARKER_PREFS = "boot_start"
        private const val MARKER_KEY = "start_sent_boot_count"

        // Set when wireless debugging was denied (or not answered) in this boot, so later boot
        // broadcasts don't ask again. "Try again" in the notification ignores it.
        private const val NOT_ALLOWED_KEY = "wifi_debugging_not_allowed_boot_count"

        // A refusal counts as "Wi-Fi info not ready yet" (retry quickly, Dimlos's finding) only
        // early in boot, shortly after Wi-Fi came up, and a few times. Any other refusal means
        // Android is asking the user whether to allow this network.
        private const val EARLY_REFUSALS_MAX = 5
        private const val EARLY_AFTER_WIFI_MS = 10_000L
        private const val EARLY_AFTER_BOOT_MS = 180_000L

        // After a refusal, how long to wait for the dialog to be reported (accessibility).
        private const val PROMPT_CHECK_MS = 800L

        // How long to wait for Allow/Deny, counting only time while the phone is unlocked
        // (the dialog can't be answered on the lock screen).
        private const val DECISION_TIMEOUT_MS = 60_000L

        private const val PROBLEM_CHANNEL_ID = "BootStartProblem"
        private const val PROBLEM_NOTIFICATION_ID = 1452

        private const val ACTION_RETRY = "moe.shizuku.manager.action.BOOT_START_RETRY"

        fun start(context: Context) {
            val i = Intent(context, DirectBootStartService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        /** Stops a running boot start (the main screen's Start button takes over). */
        fun cancel(context: Context) {
            context.stopService(Intent(context, DirectBootStartService::class.java))
            context.getSystemService(NotificationManager::class.java).cancel(PROBLEM_NOTIFICATION_ID)
        }

        private fun retryPendingIntent(context: Context): PendingIntent {
            val i = Intent(context, DirectBootStartService::class.java).setAction(ACTION_RETRY)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, PROBLEM_NOTIFICATION_ID, i, flags)
            } else {
                PendingIntent.getService(context, PROBLEM_NOTIFICATION_ID, i, flags)
            }
        }
    }

    private fun log(msg: String, tr: Throwable? = null) = BootLog.log(this, "[service] $msg", tr)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForeground must be called for every startForegroundService(), even ignored ones.
        startForeground(NOTIFICATION_ID, buildNotification())

        if (runJob?.isActive == true) {
            log("start requested while a run is still in progress - letting that run continue")
            return START_NOT_STICKY
        }

        val userRetry = intent?.action == ACTION_RETRY
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        log("==== new run: keyguardLocked=${km.isKeyguardLocked} userUnlocked=${isUserUnlocked()} sdk=${Build.VERSION.SDK_INT} bootCount=${currentBootCount()}" +
                if (userRetry) " (Try again)" else "")
        if (userRetry) {
            notificationManager().cancel(PROBLEM_NOTIFICATION_ID)
            clearNotAllowedThisBoot()
        }

        runJob = scope.launch {
            try {
                runStart()
            } catch (e: NotAllowedException) {
                // Don't hand off to AdbStartWorker: it would switch wireless debugging on again
                // and ask once more.
                log("stopping: ${e.message}")
                markNotAllowedThisBoot()
                showNotAllowedNotification(e.denied)
            } catch (e: Exception) {
                log("run FAILED", e)
                handOffAfterFailure()
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runStart() {
        // STEP 0: if a previous run already started the server, don't kill and restart it
        // (that caused a ~3s outage a few seconds after unlock). Only checkable after unlock.
        if (isUserUnlocked()) {
            val sentThisBoot = startSentThisBoot()
            val wait = if (sentThisBoot == false) QUICK_RUNNING_CHECK_MS else ALREADY_RUNNING_WAIT_MS
            log("checking for a running server (start sent earlier this boot: ${sentThisBoot ?: "unknown"}, waiting up to ${wait}ms)")
            if (isAlreadyRunning(wait)) {
                log("server already running (binder alive) - nothing to do")
                return
            }
        }

        val sent = when (val mode = ShizukuSettings.getLastLaunchMode()) {
            LaunchMethod.ROOT -> startWithRoot()
            LaunchMethod.ADB -> startWithAdb()
            else -> {
                log("no launch mode saved (=$mode) - nothing to do")
                false
            }
        }
        if (!sent) return
        markStartSentThisBoot()

        // STEP 3
        if (!isUserUnlocked()) {
            if (isAlreadyRunning(LOCKED_CONFIRM_MS)) {
                log("binder received while locked - server confirmed before unlock")
            } else {
                log("start command sent while locked, no binder within ${LOCKED_CONFIRM_MS / 1000}s - the BOOT_COMPLETED run will confirm")
            }
            return
        }
        log("waiting for binder (up to 60s)")
        Starter.waitForBinder { line -> log("binder> ${line.trimEnd()}") }
        log("server is running")
    }

    /** STEP 1: root. Same command as ShizukuReceiverStarter.rootStart. Returns true once sent. */
    private fun startWithRoot(): Boolean {
        if (!Shell.getShell().isRoot) {
            Shell.getCachedShell()?.close()
            throw IllegalStateException("launch mode is ROOT but no root shell is available")
        }
        ShizukuStateMachine.set(ShizukuStateMachine.State.STARTING)
        log("ROOT: running starter")
        val result = Shell.cmd(Starter.internalCommand).exec()
        result.out.forEach { log("root> $it") }
        result.err.forEach { log("root! $it") }
        log("ROOT: starter exit code ${result.code}")
        return true
    }

    /**
     * STEP 2: adb, either via a fixed TCP port or via wireless debugging.
     * Returns true once the start command was sent, false if adb start isn't possible here.
     */
    private suspend fun startWithAdb(): Boolean {
        val cr: ContentResolver = contentResolver

        val tcpPort = EnvironmentUtils.getAdbTcpPort()
        val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ||
                EnvironmentUtils.isTelevision() || tcpPort > 0
        if (!supported) {
            log("ADB: background start not supported on this device (needs Android 11+ or a TCP port)")
            return false
        }

        if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
            != PackageManager.PERMISSION_GRANTED) {
            log("ADB: WRITE_SECURE_SETTINGS not granted")
            ShizukuReceiverStarter.showPermissionErrorNotification(applicationContext)
            return false
        }
        // Guarded: on some Android 17 builds these writes may be refused; the shell sets
        // adb_enabled again anyway before starting the server.
        runCatching { Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1) }
            .onFailure { log("ADB: writing adb_enabled failed: $it") }
        runCatching { Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L) }
            .onFailure { log("ADB: writing adb_allowed_connection_time failed: $it") }
        log("ADB: adb_enabled=1, tcpPort=$tcpPort tcpMode=${ShizukuSettings.getTcpMode()} wifiRequired=${EnvironmentUtils.isWifiRequired()}")

        if (EnvironmentUtils.isWifiRequired() && notAllowedThisBoot()) {
            log("ADB: wireless debugging was not allowed on this network earlier in this boot - not asking again (use Try again)")
            return false
        }

        // Load the adb key while waiting for Wi-Fi and the port, not after (Nightzuku).
        val keyLoad = scope.async {
            runCatching { AdbStarter.loadKey() }
                .onFailure { log("ADB: loading the adb key early failed (retried when connecting): $it") }
                .getOrNull()
        }
        try {
            val port: Int = if (!EnvironmentUtils.isWifiRequired()) {
                log("ADB: using fixed TCP port $tcpPort, skipping Wi-Fi and mDNS")
                tcpPort
            } else {
                enableWifiDebuggingAndFindPort()
            }

            val key = keyLoad.await()
            log("ADB: connecting on port $port")
            AdbStarter.startAdb(applicationContext, port, key) { line -> log("adb> ${line.trimEnd()}") }
            return true
        } finally {
            keyLoad.cancel()
        }
    }

    /**
     * Waits for Wi-Fi, then keeps switching wireless debugging on until Android accepts it,
     * and returns its port.
     *
     * Android answers a refused attempt (not connected to Wi-Fi yet, or untrusted network) by
     * writing adb_wifi_enabled back to 0 right away, so a refusal is noticed within milliseconds
     * instead of after a discovery timeout.
     *
     * Android 17 builds that hide the setting's value (see [WirelessDebuggingDiscovery]): no
     * refusal can be seen, so each attempt runs until its window ends; the dialog watcher
     * ([WirelessDebuggingPrompt]) tells whether Android is asking Allow/Deny.
     */
    private suspend fun enableWifiDebuggingAndFindPort(): Int {
        val ctx = applicationContext
        val adbLog: (String) -> Unit = { log("ADB: $it") }

        // A stale 1 from before the reboot: reset it now, while waiting for Wi-Fi, so the first
        // attempt's write of 1 is a change Android reacts to, without a pause (Nightzuku).
        if (WirelessDebuggingDiscovery.read(ctx) == 1) {
            WirelessDebuggingDiscovery.write(ctx, 0, adbLog)
            log("ADB: wireless debugging was still on from before - switched off until Wi-Fi is up")
        }

        val wifiUp = awaitWifi(WIFI_WAIT_MS)
        var wifiSeenAt = SystemClock.elapsedRealtime()
        log("ADB: Wi-Fi available=$wifiUp (waited up to ${WIFI_WAIT_MS / 1000}s)")

        // Scan order: measured range (Settings), then ports found at earlier boots, then the rest.
        val history = AdbPortHistory.load(this)
        val calibration = AdbPortRange.load(this)
        val oddOnly = AdbPortRange.isOddOnlyScan(this)
        val scanOrder = AdbPortScanner.buildOrder(history, calibration, oddOnly)
        log("ADB: scan order: ${AdbPortScanner.describe(scanOrder, history, calibration, oddOnly)}")

        var deadline = SystemClock.elapsedRealtime() + WIRELESS_BUDGET_MS
        var attempt = 0
        var refusals = 0
        var unanswered = 0
        var watching = false
        var watchTried = false

        /** Allow/Deny handling, shared by a refusal and (hidden reads) a dialog seen. */
        suspend fun afterDialog(): Int? = when (awaitUserDecision()) {
            Decision.ALLOWED -> {
                log("ADB: allowed - looking for the port without switching again")
                val found = WirelessDebuggingDiscovery.attempt(ctx, DISCOVER_TIMEOUT_MAX_MS, scanOrder, switchOn = false, log = adbLog)
                if (found is WirelessAttempt.Found) {
                    log("ADB: port ${found.port} found via ${found.source} after Allow")
                    AdbPortHistory.record(this, found.port)
                    found.port
                } else {
                    log("ADB: no port after Allow ($found) - trying again")
                    deadline = maxOf(deadline, SystemClock.elapsedRealtime() + 30_000L)
                    null
                }
            }
            Decision.DENIED -> throw NotAllowedException(denied = true)
            Decision.NO_ANSWER -> throw NotAllowedException(denied = false)
        }

        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                attempt++
                val hidden = WirelessDebuggingDiscovery.readsHidden(ctx)

                // With hidden reads, only the dialog watcher can tell that Android asks.
                // (Accessibility services only run after unlock.)
                if (hidden && !watchTried && isUserUnlocked()) {
                    watchTried = true
                    watching = WirelessDebuggingPrompt.startWatching(ctx)
                }

                // After a refusal, a 1 means the user tapped Allow in the meantime: keep it and
                // just look for the port. Switching it off and on would make Android ask again.
                if (refusals > 0 && WirelessDebuggingDiscovery.read(ctx) == 1) {
                    log("ADB: wireless debugging was allowed meanwhile - looking for the port without switching again")
                    val found = WirelessDebuggingDiscovery.attempt(ctx, DISCOVER_TIMEOUT_MAX_MS, scanOrder, switchOn = false, log = adbLog)
                    if (found is WirelessAttempt.Found) {
                        log("ADB: port ${found.port} found via ${found.source} after Allow")
                        AdbPortHistory.record(this, found.port)
                        return found.port
                    }
                    log("ADB: no port after Allow ($found) - trying again")
                }

                // The framework only reacts to a change, so make sure the setting is 0 first.
                // With hidden reads its value is unknown: the first attempt writes 1 (no change if
                // it's on already, e.g. re-enabled by Android 17 on a trusted network), later
                // attempts switch off and on blindly.
                val resetNeeded = if (hidden) attempt > 1 else WirelessDebuggingDiscovery.read(ctx) == 1
                if (resetNeeded && WirelessDebuggingDiscovery.write(ctx, 0, adbLog)) delay(500)

                val window = (DISCOVER_TIMEOUT_FIRST_MS + unanswered * DISCOVER_TIMEOUT_STEP_MS)
                    .coerceAtMost(DISCOVER_TIMEOUT_MAX_MS)
                val attemptStartedAt = SystemClock.elapsedRealtime()
                log("ADB: attempt $attempt - switching wireless debugging on (waiting up to ${window}ms for a port)")
                when (val result = WirelessDebuggingDiscovery.attempt(ctx, window, scanOrder, switchOn = true, log = adbLog)) {
                    is WirelessAttempt.Found -> {
                        log("ADB: port ${result.port} found via ${result.source} on attempt $attempt")
                        AdbPortHistory.record(this, result.port)
                        return result.port
                    }
                    WirelessAttempt.Refused -> {
                        refusals++
                        // Give the dialog a moment to show up and be reported.
                        delay(PROMPT_CHECK_MS)
                        if (!isOnWifi()) {
                            // Refused because Wi-Fi is gone: no dialog to answer, wait for Wi-Fi.
                            log("ADB: refused - not on Wi-Fi, waiting for it")
                            awaitWifi(WIFI_WAIT_MS)
                            wifiSeenAt = SystemClock.elapsedRealtime()
                            continue
                        }
                        val now = SystemClock.elapsedRealtime()
                        val promptSeen = WirelessDebuggingPrompt.shownSince(attemptStartedAt)
                        val early = !promptSeen && refusals <= EARLY_REFUSALS_MAX &&
                                now - wifiSeenAt < EARLY_AFTER_WIFI_MS && now < EARLY_AFTER_BOOT_MS
                        if (early) {
                            val pause = if (refusals <= REFUSED_SHORT_RETRIES) REFUSED_RETRY_SHORT_MS else REFUSED_RETRY_LONG_MS
                            log("ADB: refused by Android early after Wi-Fi came up (Wi-Fi info not ready yet?), retrying in ${pause}ms")
                            delay(pause)
                            if (!isOnWifi()) awaitWifi(REFUSED_RETRY_LONG_MS)
                            continue
                        }

                        // Android is asking "Allow wireless debugging on this network?". Switching it
                        // on again now would cancel an "Allow" and ask again, so wait for the answer.
                        log("ADB: refused - network not always allowed, waiting for Allow/Deny (dialog seen: $promptSeen)")
                        afterDialog()?.let { return it }
                    }
                    WirelessAttempt.NoPort -> {
                        if (hidden && WirelessDebuggingPrompt.shownSince(attemptStartedAt)) {
                            log("ADB: no port, and Android asks Allow/Deny (setting hidden by Android 17) - waiting for the answer")
                            afterDialog()?.let { return it }
                        } else {
                            unanswered++
                            log("ADB: no port within ${window}ms - retrying" + if (hidden) " (setting hidden by Android 17)" else "")
                        }
                    }
                }
            }
        } finally {
            if (watching) WirelessDebuggingPrompt.stopWatching(ctx)
        }
        throw IllegalStateException("wireless debugging port not found within ${WIRELESS_BUDGET_MS / 1000}s ($attempt attempts, $refusals refused)")
    }

    /**
     * Waits for the answer to "Allow wireless debugging on this network?":
     *  - Allow: Android switches adb_wifi_enabled to 1 itself, so a settings observer sees it
     *    (with Android 17's hidden reads only the tap on Allow shows it).
     *  - Deny: nothing changes in the settings; only [WirelessDebuggingPrompt] sees the tap
     *    (it switches the autopilot accessibility service on for the wait).
     *  - Otherwise NO_ANSWER after [DECISION_TIMEOUT_MS] of unlocked time.
     */
    private suspend fun awaitUserDecision(): Decision {
        val ctx = applicationContext
        val cr = ctx.contentResolver
        WirelessDebuggingPrompt.awaitingAnswer = true
        val watching = WirelessDebuggingPrompt.startWatching(ctx)
        try {
            return callbackFlow<Decision> {
                val observer = object : ContentObserver(null) {
                    override fun onChange(selfChange: Boolean) {
                        if (WirelessDebuggingDiscovery.read(ctx) == 1) trySend(Decision.ALLOWED)
                    }
                }
                val observing = runCatching {
                    cr.registerContentObserver(Settings.Global.getUriFor(ADB_WIFI_ENABLED), false, observer)
                }.isSuccess
                // Answered between the refusal and now?
                if (WirelessDebuggingDiscovery.read(ctx) == 1) trySend(Decision.ALLOWED)

                val taps = launch {
                    WirelessDebuggingPrompt.answers.collect { answer ->
                        trySend(if (answer == WirelessDebuggingPrompt.Answer.DENY) Decision.DENIED else Decision.ALLOWED)
                    }
                }
                val timeout = launch {
                    var unlockedWaited = 0L
                    while (isActive && unlockedWaited < DECISION_TIMEOUT_MS) {
                        delay(1_000)
                        if (!isKeyguardLocked()) unlockedWaited += 1_000
                    }
                    trySend(Decision.NO_ANSWER)
                }

                awaitClose {
                    taps.cancel()
                    timeout.cancel()
                    if (observing) runCatching { cr.unregisterContentObserver(observer) }
                }
            }.first().also { log("ADB: user decision: $it") }
        } finally {
            WirelessDebuggingPrompt.awaitingAnswer = false
            if (watching) WirelessDebuggingPrompt.stopWatching(ctx)
        }
    }

    private fun isKeyguardLocked(): Boolean =
        (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    private fun notificationManager() =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    /** Tells the user that the boot start stopped, with "Try again". */
    private fun showNotAllowedNotification(denied: Boolean) {
        val nm = notificationManager()
        nm.createNotificationChannel(
            NotificationChannel(PROBLEM_CHANNEL_ID, getString(R.string.boot_start_problem_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val text = getString(if (denied) R.string.boot_start_not_allowed_denied else R.string.boot_start_not_allowed_no_answer)
        val notification = NotificationCompat.Builder(this, PROBLEM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.boot_start_not_allowed_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .addAction(R.drawable.ic_server_restart, getString(R.string.boot_start_try_again), retryPendingIntent(this))
            .build()
        nm.notify(PROBLEM_NOTIFICATION_ID, notification)
    }

    private fun isOnWifi(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (e: Exception) {
        false
    }

    /**
     * Suspends until a Wi-Fi network is available, or [timeoutMs] elapses.
     * Returns true if Wi-Fi is up. Never throws: on any problem it logs and returns false.
     */
    private suspend fun awaitWifi(timeoutMs: Long): Boolean {
        return try {
            if (isOnWifi()) {
                log("awaitWifi: already on Wi-Fi")
                return true
            }
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val result = withTimeoutOrNull(timeoutMs) {
                callbackFlow {
                    val callback = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            trySend(true)
                        }
                    }
                    val request = NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .build()
                    cm.registerNetworkCallback(request, callback)
                    awaitClose { cm.unregisterNetworkCallback(callback) }
                }.first()
            }
            if (result == true) log("awaitWifi: Wi-Fi became available") else log("awaitWifi: timed out")
            result == true
        } catch (e: SecurityException) {
            log("awaitWifi: SecurityException (ACCESS_NETWORK_STATE missing?) - falling back to a fixed wait", e)
            delay(timeoutMs.coerceAtMost(30_000L))
            false
        } catch (e: Exception) {
            log("awaitWifi: unexpected error", e)
            false
        }
    }

    /** Waits up to [timeoutMs] for the binder of a running server. */
    private suspend fun isAlreadyRunning(timeoutMs: Long = ALREADY_RUNNING_WAIT_MS): Boolean =
        withTimeoutOrNull(timeoutMs) {
            while (!Shizuku.pingBinder()) delay(250)
            true
        } ?: false

    // ---- per-boot marker (device-encrypted, so it works before unlock) ----

    private fun currentBootCount(): Int =
        Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun markerPrefs() =
        createDeviceProtectedStorageContext().getSharedPreferences(MARKER_PREFS, Context.MODE_PRIVATE)

    private fun markStartSentThisBoot() {
        val bootCount = currentBootCount()
        if (bootCount >= 0) markerPrefs().edit().putInt(MARKER_KEY, bootCount).commit()
    }

    private fun markNotAllowedThisBoot() {
        markerPrefs().edit().putInt(NOT_ALLOWED_KEY, currentBootCount()).commit()
    }

    private fun clearNotAllowedThisBoot() {
        markerPrefs().edit().remove(NOT_ALLOWED_KEY).commit()
    }

    /** True if wireless debugging was denied or not answered earlier in this boot. */
    private fun notAllowedThisBoot(): Boolean {
        val bootCount = currentBootCount()
        return bootCount >= 0 && markerPrefs().getInt(NOT_ALLOWED_KEY, -1) == bootCount
    }

    /** true/false if known, null if the boot count isn't available on this device. */
    private fun startSentThisBoot(): Boolean? {
        val bootCount = currentBootCount()
        if (bootCount < 0) return null
        return markerPrefs().getInt(MARKER_KEY, -1) == bootCount
    }

    /**
     * Before unlock: do nothing, the BOOT_COMPLETED run after unlock tries again.
     * After unlock: if the server still isn't up, hand over to the normal AdbStartWorker path,
     * which retries with backoff and shows the "Attempt now" notification.
     */
    private suspend fun handOffAfterFailure() {
        if (!isUserUnlocked()) {
            log("failure while locked - the BOOT_COMPLETED run will retry after unlock")
            return
        }
        if (isAlreadyRunning()) {
            log("server is running despite the error - nothing to hand off")
            ShizukuStateMachine.update()
            return
        }
        log("handing over to ShizukuReceiverStarter (AdbStartWorker retries)")
        ShizukuStateMachine.update()
        ShizukuReceiverStarter.start(applicationContext)
    }

    private fun isUserUnlocked(): Boolean = try {
        (getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked
    } catch (e: Exception) {
        false
    }

    override fun onDestroy() {
        if (runJob?.isActive == true) log("stopped before the run finished (cancelled)")
        scope.cancel()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Start on boot",
            NotificationManager.IMPORTANCE_LOW
        )
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle("Starting Shizuku…")
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}
