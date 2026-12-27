package moe.shizuku.manager.adb

import android.content.ComponentName
import android.content.Context
import android.content.res.Resources
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import moe.shizuku.manager.utils.BootLog

/**
 * Recognises Android's "Allow wireless debugging on this network?" dialog and which button
 * was tapped, so the boot start can stop asking after "Deny" instead of re-triggering it.
 *
 * Android gives apps no signal for "Deny": it writes adb_wifi_enabled = 0, which is already 0,
 * so nothing changes. "Allow" is visible without help (adb_wifi_enabled becomes 1). The tap
 * itself is only visible to an accessibility service, so [PairingAutopilotService] forwards its
 * System UI events here ([onEvent]). The service normally switches itself off after pairing, so
 * [startWatching] switches it on just for the wait (it only starts the pairing flow when a run
 * is pending) and [stopWatching] switches it off again. If that isn't possible, the boot start
 * falls back to a timeout.
 *
 * The dialog is System UI's WifiDebuggingActivity (an AlertActivity): Allow is the positive
 * button (android:id/button1), Deny/Cancel the negative one (android:id/button2). If the view
 * id isn't reported, the button text is compared with System UI's and Android's own labels,
 * so it works in any language.
 */
object WirelessDebuggingPrompt {

    enum class Answer { ALLOW, DENY }

    private const val SYSTEMUI = "com.android.systemui"

    @Volatile
    private var promptVisible = false

    /** SystemClock.elapsedRealtime() when the dialog was last seen, 0 if never. */
    @Volatile
    var lastShownAt = 0L
        private set

    private val _answers = MutableSharedFlow<Answer>(extraBufferCapacity = 8)

    /** Taps on Allow or Deny, as they happen. */
    val answers: SharedFlow<Answer> = _answers

    /**
     * Set while the boot start waits for an answer. Then a tap on the dialog buttons also
     * counts if the dialog's window wasn't reported (e.g. it opened before the accessibility
     * service was connected after unlock).
     */
    @Volatile
    var awaitingAnswer = false

    /** True if taps can be recognised right now (the autopilot accessibility service runs). */
    val canSeeTaps: Boolean get() = PairingAutopilotService.isConnected()

    fun shownSince(time: Long): Boolean = lastShownAt != 0L && lastShownAt >= time

    @Volatile
    private var enabledByUs = false

    // startWatching/stopWatching can nest (boot start + its Allow/Deny wait).
    private var watchers = 0

    @Volatile
    private var accessibilityEnabledByUs = false

    /**
     * Makes sure the autopilot accessibility service runs, so taps on the dialog can be seen.
     * Needs WRITE_SECURE_SETTINGS (the ADB start has it). Returns false if it couldn't; call
     * [stopWatching] only after a true.
     */
    @Synchronized
    fun startWatching(context: Context): Boolean = runCatching {
        watchers++
        if (watchers > 1) return@runCatching true
        val cr = context.contentResolver
        val me = ComponentName(context, PairingAutopilotService::class.java)
        val enabled = enabledServices(context)
        if (enabled.none { ComponentName.unflattenFromString(it) == me }) {
            Settings.Secure.putString(
                cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                (enabled + me.flattenToString()).joinToString(":")
            )
            enabledByUs = true
        }
        if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            accessibilityEnabledByUs = true
        }
        BootLog.log(context, "[prompt] watching the dialog (service switched on: $enabledByUs)")
        true
    }.getOrElse {
        BootLog.log(context, "[prompt] can't switch the accessibility service on: $it")
        watchers--   // a failed start needs no stopWatching
        false
    }

    /** Undoes [startWatching] (the last one), unless a pairing run uses the service now. */
    @Synchronized
    fun stopWatching(context: Context) {
        if (watchers > 0) watchers--
        if (watchers > 0) return
        val switchOff = enabledByUs && !PairingAutopilotService.isRunning
        if (switchOff) runCatching {
            val cr = context.contentResolver
            val me = ComponentName(context, PairingAutopilotService::class.java)
            val rest = enabledServices(context).filter { ComponentName.unflattenFromString(it) != me }
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, rest.joinToString(":"))
            if (accessibilityEnabledByUs && rest.isEmpty()) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }
            BootLog.log(context, "[prompt] stopped watching, service switched off again")
        }.onFailure { BootLog.log(context, "[prompt] can't switch the accessibility service off: $it") }
        enabledByUs = false
        accessibilityEnabledByUs = false
    }

    private fun enabledServices(context: Context): List<String> =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.split(":")?.filter { it.isNotBlank() } ?: emptyList()

    /** Called by [PairingAutopilotService] for every event; ignores everything else cheaply. */
    fun onEvent(context: Context, event: AccessibilityEvent) {
        if (event.packageName?.toString() != SYSTEMUI) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val cls = event.className?.toString().orEmpty()
                if (cls.contains("WifiDebugging", ignoreCase = true)) {
                    promptVisible = true
                    lastShownAt = SystemClock.elapsedRealtime()
                    BootLog.log(context, "[prompt] wireless debugging dialog shown ($cls)")
                } else if (cls.endsWith("Activity")) {
                    promptVisible = false
                }
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                if (!promptVisible && !awaitingAnswer) return
                val answer = answerFor(context, event) ?: return
                promptVisible = false
                BootLog.log(context, "[prompt] user tapped $answer")
                _answers.tryEmit(answer)
            }
        }
    }

    private fun answerFor(context: Context, event: AccessibilityEvent): Answer? {
        when (runCatching { event.source?.viewIdResourceName }.getOrNull()) {
            "android:id/button1" -> return Answer.ALLOW
            "android:id/button2" -> return Answer.DENY
        }
        val text = event.text.joinToString(" ").trim()
        if (text.isEmpty()) return null
        if (labels(context, deny = true).any { it.equals(text, ignoreCase = true) }) return Answer.DENY
        if (labels(context, deny = false).any { it.equals(text, ignoreCase = true) }) return Answer.ALLOW
        return null
    }

    /** The dialog's button labels in the current language, from System UI and Android. */
    private fun labels(context: Context, deny: Boolean): List<String> {
        val names = if (deny) listOf("wifi_debugging_deny", "usb_debugging_deny") else listOf("wifi_debugging_allow", "usb_debugging_allow")
        val fromSystemUi = runCatching {
            val res = context.packageManager.getResourcesForApplication(SYSTEMUI)
            names.mapNotNull { name ->
                res.getIdentifier(name, "string", SYSTEMUI).takeIf { it != 0 }?.let { res.getString(it) }
            }
        }.getOrDefault(emptyList())
        val fromAndroid = if (deny) listOf(Resources.getSystem().getString(android.R.string.cancel)) else emptyList()
        return fromSystemUi + fromAndroid
    }
}
