package io.github.muntashirakon.bcl.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.topjohnwu.superuser.Shell
import io.github.muntashirakon.bcl.Constants
import io.github.muntashirakon.bcl.PreUnlockChargeService
import io.github.muntashirakon.bcl.Utils

/**
 * Created by Michael on 20.04.2017.
 *
 * Triggered when the phone finished booting.
 * Checks whether power supply is attached and starts the foreground service if necessary.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED == intent.action) {
            startPreUnlockEnforcement(context.applicationContext)
            return
        }
        if (Intent.ACTION_BOOT_COMPLETED != intent.action) {
            return
        }

        startWhenRootIsReady(context.applicationContext, goAsync(), 0)
    }

    /**
     * Right after BOOT_COMPLETED the su daemon may not accept commands yet, and commands issued
     * then fail silently. If the device booted with the charger already attached no
     * ACTION_POWER_CONNECTED is broadcast either, so nothing would recover the limit. Wait for a
     * root shell before applying it.
     *
     * If su isn't ready libsu falls back to a plain shell and keeps handing that one out for the
     * rest of the process, so it is closed (see PreUnlockChargeService) and a few more attempts are
     * made. The broadcast is released after the first failure rather than held while waiting.
     * If root never shows up the service is started anyway.
     */
    private fun startWhenRootIsReady(context: Context, pendingResult: PendingResult?, attempt: Int) {
        Shell.getShell { shell ->
            if (!shell.isRoot) {
                shell.close()
                pendingResult?.finish()
                if (attempt < RETRY_DELAYS_MS.size) {
                    Handler(Looper.getMainLooper()).postDelayed(
                        { startWhenRootIsReady(context, null, attempt + 1) }, RETRY_DELAYS_MS[attempt]
                    )
                } else {
                    // Last resort. The shell was closed above, so the service's first write builds a
                    // new one. Better than giving up for good: the limit may have been applied before
                    // the unlock (see PreUnlockChargeService) with nothing left to lift it.
                    Log.e(TAG, "No root shell after ${attempt + 1} attempts, starting the service anyway")
                    Utils.startServiceIfLimitEnabled(context)
                }
                return@getShell
            }
            try {
                Utils.setVoltageThreshold(null, true, context, null)
                Utils.startServiceIfLimitEnabled(context)
                Shell.cmd("cat ${Utils.getVoltageFile()}").submit {
                    if (it.out.isNotEmpty()) {
                        Utils.getSettings(context).edit()
                            .putString(Constants.DEFAULT_VOLTAGE_LIMIT, it.out[0]).apply()
                    }
                }
            } finally {
                pendingResult?.finish()
            }
        }
    }

    /**
     * After a reboot BOOT_COMPLETED only arrives once the user has unlocked the device. Until
     * then, enforce the limit from the direct boot mirror (see PreUnlockChargeService).
     */
    private fun startPreUnlockEnforcement(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
            && !Utils.isUserUnlocked(context)
            && Utils.getDirectBootPrefs(context).getBoolean(Constants.CHARGE_LIMIT_ENABLED, false)
        ) {
            ContextCompat.startForegroundService(context, Intent(context, PreUnlockChargeService::class.java))
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
        /** Waits before each retry: the common case, root needing just a few seconds, recovers sooner. */
        val RETRY_DELAYS_MS = longArrayOf(2_000, 5_000, 10_000, 20_000, 30_000)
    }
}
