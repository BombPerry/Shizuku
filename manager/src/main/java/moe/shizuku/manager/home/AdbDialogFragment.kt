package moe.shizuku.manager.home

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.app.Dialog
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.R
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.AdbPortHistory
import moe.shizuku.manager.adb.WirelessDebuggingDiscovery
import moe.shizuku.manager.adb.WirelessDebuggingDiscovery.Attempt
import moe.shizuku.manager.adb.WirelessDebuggingPrompt
import moe.shizuku.manager.databinding.AdbDialogBinding
import moe.shizuku.manager.starter.StarterActivity
import moe.shizuku.manager.utils.BootLog
import moe.shizuku.manager.utils.SettingsPage

/**
 * Start with wireless debugging from the main screen.
 *
 * With WRITE_SECURE_SETTINGS (granted once Shizuku has run), Shizuku goes through the steps
 * itself and shows each one: Wi-Fi connected? wireless debugging already on (then just find
 * its port)? otherwise switch it on; if Android asks "Allow wireless debugging on this
 * network?", wait for Allow (port found without switching again) or Deny (stop, offer Try
 * again). The port is found by loopback scan and mDNS.
 *
 * Android 17 builds that hide the setting's value from apps ([WirelessDebuggingDiscovery]):
 * no "already on" check and no refusal can be seen; whether Android asked is still visible
 * (its dialog pauses this screen), and after it closes a short port search tells Allow from
 * Deny.
 *
 * Without that permission, the old behaviour: the user switches wireless debugging on in
 * Developer options and the port is found by mDNS.
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbDialogFragment : DialogFragment() {

    private companion object {
        const val LOOK_ONLY_MS = 4_000L
        const val DISCOVER_MS = 15_000L
        const val PROMPT_CHECK_MS = 1_500L
        const val AFTER_PROMPT_LOOK_MS = 6_000L
        const val QUICK_RETRIES = 3
    }

    private lateinit var binding: AdbDialogBinding
    private var legacyMdns: AdbMdns? = null
    private val port = MutableLiveData<Int>()
    private var checkJob: Job? = null

    // Android's Allow/Deny dialog is an activity on top of ours: it pauses us while shown.
    private val pauses = MutableStateFlow(0)
    private val resumed = MutableStateFlow(true)

    private class StopException(@StringRes val messageRes: Int) : Exception()

    private class Denied : Exception()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    resumed.value = false
                    pauses.value = pauses.value + 1
                }
                Lifecycle.Event.ON_RESUME -> resumed.value = true
                else -> {}
            }
        })
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        binding = AdbDialogBinding.inflate(layoutInflater)

        val canSwitch = canSwitchItself()
        val builder = MaterialAlertDialogBuilder(context).apply {
            setTitle(if (canSwitch) R.string.adb_start_title else R.string.dialog_adb_discovery)
            setView(binding.root)
            setNegativeButton(android.R.string.cancel, null)
            setPositiveButton(R.string.development_settings, null)
            if (canSwitch) setNeutralButton(R.string.boot_start_try_again, null)
        }
        val dialog = builder.create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener { onDialogShow(dialog) }
        return dialog
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        checkJob?.cancel()
        legacyMdns?.stop()
    }

    private fun canSwitchItself(): Boolean =
        requireContext().checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun onDialogShow(dialog: AlertDialog) {
        val context = dialog.context

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            SettingsPage.Developer.HighlightWirelessDebugging.launch(context)
        }

        port.observe(this) {
            if (it > 65535 || it < 1) return@observe
            port.removeObservers(this)
            startAndDismiss(it)
        }

        if (canSwitchItself()) {
            binding.message.isVisible = false
            binding.toggleHint.isVisible = false
            binding.status.isVisible = true
            val retry = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            retry.setOnClickListener { runChecks(dialog) }
            runChecks(dialog)
        } else {
            // Old behaviour: the user switches wireless debugging on, mDNS finds the port.
            legacyMdns = AdbMdns(context, AdbMdns.TLS_CONNECT) { port.postValue(it.second) }
                .also { it.start() }
        }
    }

    private fun runChecks(dialog: AlertDialog) {
        val retry = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        retry.isVisible = false
        checkJob?.cancel()
        checkJob = lifecycleScope.launch {
            try {
                val found = findPort()
                step(getString(R.string.adb_start_step_found, found))
                port.value = found
            } catch (e: Denied) {
                fail(R.string.adb_start_failed_denied, retry)
            } catch (e: StopException) {
                fail(e.messageRes, retry)
            }
        }
    }

    /** The checks, in order. Returns the port or throws [Denied] / [StopException]. */
    private suspend fun findPort(): Int {
        val context = requireContext().applicationContext
        val order = WirelessDebuggingDiscovery.scanOrder(context)
        val scanLog: (String) -> Unit = { BootLog.log(context, "[manual] $it") }
        var quickRetries = 0

        while (true) {
            // 1. Wi-Fi
            if (!WirelessDebuggingDiscovery.isOnWifi(context)) {
                step(getString(R.string.adb_start_step_wifi))
                WirelessDebuggingDiscovery.awaitWifi(context)
            }

            // 2. Already on? Then only look for the port: switching it would change the port
            //    and, on a network that isn't always allowed, make Android ask again.
            //    (With hidden reads, step 3 covers it: writing 1 changes nothing if it's on.)
            if (WirelessDebuggingDiscovery.isEnabled(context) == true) {
                step(getString(R.string.adb_start_step_looking))
                val r = WirelessDebuggingDiscovery.attempt(context, LOOK_ONLY_MS, order, switchOn = false, log = scanLog)
                if (r is Attempt.Found) return found(context, r)
                // On, but nothing answers (stale setting): switch it off so switching on below
                // is a change Android reacts to.
                if (WirelessDebuggingDiscovery.isEnabled(context) == true &&
                    WirelessDebuggingDiscovery.write(context, 0, scanLog)) {
                    delay(500)
                }
            }

            // 3. Switch it on.
            step(getString(R.string.adb_start_step_switching))
            val pausesBefore = pauses.value
            val startedAt = SystemClock.elapsedRealtime()
            when (val r = WirelessDebuggingDiscovery.attempt(context, DISCOVER_MS, order, switchOn = true, log = scanLog)) {
                is Attempt.Found -> return found(context, r)
                Attempt.NoPort -> {
                    // With hidden reads a refusal looks like this too: did Android ask?
                    val asked = pauses.value > pausesBefore || WirelessDebuggingPrompt.shownSince(startedAt)
                    if (!WirelessDebuggingDiscovery.readsHidden(context) || !asked) {
                        throw StopException(R.string.adb_start_failed_no_port)
                    }
                    step(getString(R.string.adb_start_step_prompt))
                    BootLog.log(context, "[manual] no port and Android asked (setting hidden) - waiting for the dialog to close")
                    resumed.first { it }
                    step(getString(R.string.adb_start_step_allowed))
                    val a = WirelessDebuggingDiscovery.attempt(context, AFTER_PROMPT_LOOK_MS, order, switchOn = false, log = scanLog)
                    if (a is Attempt.Found) return found(context, a)
                    BootLog.log(context, "[manual] no port after the dialog closed - counted as denied")
                    throw Denied()
                }
                Attempt.Refused -> {
                    if (!WirelessDebuggingDiscovery.isOnWifi(context)) continue // back to step 1

                    // 4. Refused: is Android asking? Its dialog covers (pauses) this screen.
                    val asked = withTimeoutOrNull(PROMPT_CHECK_MS) { pauses.first { it > pausesBefore } } != null ||
                            WirelessDebuggingPrompt.shownSince(startedAt)
                    if (!asked) {
                        // No dialog: Wi-Fi details not ready yet, or a cancelled background start
                        // just switched it off. Try again a few times.
                        if (++quickRetries > QUICK_RETRIES) throw StopException(R.string.adb_start_failed_refused)
                        step(getString(R.string.adb_start_step_retrying))
                        delay(1_000)
                        continue
                    }

                    step(getString(R.string.adb_start_step_prompt))
                    BootLog.log(context, "[manual] Android asks Allow/Deny - waiting")
                    if (!awaitAllow(pausesBefore)) {
                        BootLog.log(context, "[manual] denied")
                        throw Denied()
                    }
                    BootLog.log(context, "[manual] allowed")
                    step(getString(R.string.adb_start_step_allowed))
                    val a = WirelessDebuggingDiscovery.attempt(context, DISCOVER_MS, order, switchOn = false, log = scanLog)
                    if (a is Attempt.Found) return found(context, a)
                    throw StopException(R.string.adb_start_failed_no_port)
                }
            }
        }
    }

    /**
     * True on Allow (Android switches the setting on itself), false on Deny: Android's dialog
     * closed, this screen is back, and the setting is still off.
     */
    private suspend fun awaitAllow(pausesBefore: Int): Boolean {
        val context = requireContext().applicationContext
        val cr = context.contentResolver
        fun isOn() = WirelessDebuggingDiscovery.read(context) == 1
        return callbackFlow {
            val observer = object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    if (isOn()) trySend(true)
                }
            }
            val observing = runCatching {
                cr.registerContentObserver(Settings.Global.getUriFor(WirelessDebuggingDiscovery.ADB_WIFI_ENABLED), false, observer)
            }.isSuccess
            if (isOn()) trySend(true)

            val back = launch {
                pauses.first { it > pausesBefore }
                resumed.first { it }
                delay(700) // let a just-tapped Allow arrive first
                trySend(isOn())
            }
            awaitClose {
                back.cancel()
                if (observing) runCatching { cr.unregisterContentObserver(observer) }
            }
        }.first()
    }

    private fun found(context: android.content.Context, r: Attempt.Found): Int {
        BootLog.log(context, "[manual] port ${r.port} found via ${r.source}")
        AdbPortHistory.record(context, r.port)
        return r.port
    }

    private fun step(text: String) {
        binding.status.text = text
    }

    private fun fail(@StringRes messageRes: Int, retry: android.widget.Button) {
        binding.status.setText(messageRes)
        retry.isVisible = true
    }

    private fun startAndDismiss(port: Int) {
        val intent = Intent(context, StarterActivity::class.java).apply {
            putExtra(StarterActivity.EXTRA_PORT, port)
        }
        requireContext().startActivity(intent)

        dismissAllowingStateLoss()
    }

    fun show(fragmentManager: FragmentManager) {
        if (fragmentManager.isStateSaved) return
        // Only one: a new start replaces a dialog that is still open.
        (fragmentManager.findFragmentByTag(javaClass.simpleName) as? DialogFragment)?.dismissAllowingStateLoss()
        show(fragmentManager, javaClass.simpleName)
    }
}
