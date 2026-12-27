package moe.shizuku.manager.starter

import android.app.NotificationManager
import android.content.Context
import androidx.work.WorkManager
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import moe.shizuku.manager.service.DirectBootStartService
import moe.shizuku.manager.utils.BootLog
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.worker.AdbStartWorker

/**
 * A start from the main screen always wins: it cancels every start that runs in the
 * background, so nothing switches wireless debugging under it or blocks it with
 * "already starting".
 *
 * A server that is running doesn't need stopping here: the starter replaces the old server
 * process when the new one starts.
 */
object StartCoordinator {

    fun cancelOtherStarts(context: Context) {
        val app = context.applicationContext

        // Background start with retries (notification "Attempt now" / after a failed boot start).
        WorkManager.getInstance(app).cancelUniqueWork("adb_start_worker")

        // Start on boot, including one that waits for Allow/Deny.
        DirectBootStartService.cancel(app)

        val nm = app.getSystemService(NotificationManager::class.java)
        nm.cancel(ShizukuReceiverStarter.NOTIFICATION_ID)
        nm.cancel(AdbStartWorker.NOTIFICATION_ID)

        // A start that failed or was cancelled can leave the state on STARTING, which made the
        // button answer "already starting in the background" although nothing was starting.
        val state = ShizukuStateMachine.update()
        BootLog.log(app, "[manual] Start button: background starts cancelled, server state $state")
    }
}
