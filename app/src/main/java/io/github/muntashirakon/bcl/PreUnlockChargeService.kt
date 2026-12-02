package io.github.muntashirakon.bcl

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.topjohnwu.superuser.Shell
import io.github.muntashirakon.bcl.Constants.CHARGE_LIMIT_ENABLED
import io.github.muntashirakon.bcl.Constants.CHARGE_OFF_KEY
import io.github.muntashirakon.bcl.Constants.CHARGE_ON_KEY
import io.github.muntashirakon.bcl.Constants.FILE_KEY
import io.github.muntashirakon.bcl.Constants.LIMIT
import io.github.muntashirakon.bcl.Constants.MIN
import io.github.muntashirakon.bcl.settings.PrefsFragment

/**
 * Bare-bones limit enforcer for the time between a reboot and the first unlock.
 *
 * BOOT_COMPLETED is only delivered after the first unlock, and the settings are unreadable until
 * then, so without this the battery would charge past the limit while the device sits at the PIN
 * prompt. This reads the mirror kept by [Utils.syncDirectBootSettings] and applies the same rule
 * as BatteryReceiver (off at or above the limit, on below the recharge threshold). It stops
 * itself when the user unlocks, and the regular [ForegroundService] takes over via BootReceiver.
 */
@RequiresApi(Build.VERSION_CODES.N)
class PreUnlockChargeService : Service() {

    /** The last state written and read back successfully, so it isn't written again for nothing. */
    @Volatile
    private var applied: String? = null

    /** When [applied] was last confirmed ([SystemClock.elapsedRealtime]). */
    @Volatile
    private var appliedAt = 0L

    /** When the attempt in flight started, see [enforce]. 0 if there is none. */
    @Volatile
    private var attemptStartedAt = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_UNLOCKED) {
                stopSelf()
            } else {
                enforce(intent)
            }
        }
    }

    override fun onCreate() {
        val notificationManager = NotificationManagerCompat.from(this)
        notificationManager.createNotificationChannel(
            NotificationChannelCompat.Builder(
                Constants.FOREGROUND_SERVICE_NOTIFICATION_CHANNEL_ID,
                NotificationManagerCompat.IMPORTANCE_LOW
            ).setName("Charge Limit Status").build()
        )
        Utils.startForeground(
            this,
            NOTIFICATION_ID,
            NotificationCompat.Builder(this, Constants.FOREGROUND_SERVICE_NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notif_maintain)
                .setContentTitle(getString(R.string.pre_unlock_notification_title))
                .setOngoing(true)
                .build()
        )

        // The sticky battery broadcast is delivered right away, which applies the limit once.
        registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_USER_UNLOCKED)
        })
        // Nothing to do if there is no lock screen or the unlock already happened
        if (Utils.isUserUnlocked(this)) {
            stopSelf()
        }
    }

    private fun enforce(batteryIntent: Intent) {
        val mirror = Utils.getDirectBootPrefs(this)
        if (!mirror.getBoolean(CHARGE_LIMIT_ENABLED, false)) {
            stopSelf()
            return
        }
        val level = Utils.getBatteryLevel(batteryIntent)
        val limit = mirror.getInt(LIMIT, Constants.DEFAULT_LIMIT_PC)
        val min = mirror.getInt(MIN, limit - 2)
        val stop = level >= limit
        val newState = when {
            stop -> mirror.getString(CHARGE_OFF_KEY, Constants.DEFAULT_DISABLED)
            level < min -> mirror.getString(CHARGE_ON_KEY, Constants.DEFAULT_ENABLED)
            else -> return // between the thresholds: leave things as they are
        } ?: return

        // Like BatteryReceiver: write when the state changes, and write again if the device keeps
        // charging past the limit although the stop has been applied (if "Enforce Charge Limit" is on).
        // A write only counts once it has been read back, so a failed one is retried on the next
        // update (root may not be ready yet this early in the boot).
        // The status can lag behind a write that just went through, so it isn't trusted right after one.
        val now = SystemClock.elapsedRealtime()
        val stillCharging = stop
            && mirror.getBoolean(PrefsFragment.KEY_ENFORCE_CHARGE_LIMIT, true)
            && batteryIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
            && now - appliedAt >= STATUS_SETTLE_MS
        if (newState == applied && !stillCharging) {
            return
        }

        // Only one attempt at a time, as they would pile up behind a root shell that is still starting.
        if (attemptStartedAt != 0L && now - attemptStartedAt < ATTEMPT_TIMEOUT_MS) {
            return
        }
        attemptStartedAt = now
        val file = mirror.getString(FILE_KEY, Constants.DEFAULT_FILE)!!
        Shell.getShell { shell ->
            if (shell.isRoot) {
                Utils.writeCtrlFile(file, newState) { confirmed ->
                    if (confirmed) {
                        applied = newState
                        appliedAt = SystemClock.elapsedRealtime()
                    }
                    attemptStartedAt = 0L
                }
            } else {
                // su wasn't ready, so libsu fell back to a plain shell. It would keep handing out
                // that shell for the rest of the process, taking root away from this service's later
                // attempts and from the service started after unlock. Closing it makes the next
                // Shell.getShell() build a new one.
                shell.close()
                attemptStartedAt = 0L
            }
        }
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private companion object {
        const val NOTIFICATION_ID = 2
        const val ATTEMPT_TIMEOUT_MS = 30_000L
        const val STATUS_SETTLE_MS = 15_000L
    }
}
