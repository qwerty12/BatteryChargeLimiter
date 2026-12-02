package io.github.muntashirakon.bcl

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.annotation.WorkerThread
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.preference.PreferenceManager
import com.google.android.material.internal.ViewUtils.doOnApplyWindowInsets
import com.topjohnwu.superuser.Shell
import io.github.muntashirakon.bcl.Constants.CHARGE_LIMIT_ENABLED
import io.github.muntashirakon.bcl.Constants.CHARGE_OFF_KEY
import io.github.muntashirakon.bcl.Constants.CHARGE_ON_KEY
import io.github.muntashirakon.bcl.Constants.CHARGING_CHANGE_TOLERANCE_MS
import io.github.muntashirakon.bcl.Constants.DEFAULT_DISABLED
import io.github.muntashirakon.bcl.Constants.DEFAULT_ENABLED
import io.github.muntashirakon.bcl.Constants.DEFAULT_FILE
import io.github.muntashirakon.bcl.Constants.FILE_KEY
import io.github.muntashirakon.bcl.Constants.LIMIT
import io.github.muntashirakon.bcl.Constants.MIN
import io.github.muntashirakon.bcl.Constants.NOTIFICATION_LIVE
import io.github.muntashirakon.bcl.Constants.SETTINGS
import io.github.muntashirakon.bcl.activities.MainActivity
import io.github.muntashirakon.bcl.settings.PrefsFragment
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.json.JSONArray


object Utils {
    private val TAG = Utils::class.java.simpleName
    const val CHARGE_ON = 0
    const val CHARGE_OFF = 1

    // remember pending state change
    private var changePending: Long = 0

    // remember initialization
    private var cfInitialized: Boolean = false

    /**
     * Inform the BatteryReceiver instance(es) to ignore events for CHARGING_CHANGE_TOLERANCE_MS,
     * in order to let the state change settle.
     */
    private fun setChangePending() {
        // update changePending to prevent concurrent state changes before execution
        changePending = System.currentTimeMillis()
    }

    /**
     * Returns whether some change happened at most CHARGING_CHANGE_TOLERANCE_MS ago.
     *
     * @return Whether state change is pending
     */
    fun isChangePending(tolerance: Long): Boolean {
        return System.currentTimeMillis() <= changePending + tolerance
    }

    val executor: ExecutorService = Executors.newSingleThreadExecutor()

    fun changeState(context: Context, chargeMode: Int) {
        val preferences = getPrefs(context)
        val alwaysWrite = preferences.getBoolean(PrefsFragment.KEY_ALWAYS_WRITE_CF, false)

        val file = getCtrlFileData(context)
        val newState = if (chargeMode == CHARGE_ON) {
            getCtrlEnabledData(context)
        } else {
            getCtrlDisabledData(context)
        }

        if (alwaysWrite) {
            writeCtrlFile(file, newState)
        } else {
            Shell.cmd("cat $file").submit {
                if (it.out.isEmpty() || it.out[0] != newState) {
                    setChangePending()
                    writeCtrlFile(file, newState)
                }
            }
        }
    }

    /**
     * Writes [newState] to the control [file] and reads it back.
     *
     * The preparation must not be chained to the write with `&&`: on sysfs
     * `mount -o rw,remount <file>` can fail (the file is not a mount point), and
     * with `&&` that skipped the `echo` as well, silently losing the first write
     * of every process. The preparation is therefore run unconditionally with `;`
     * and repeated until a write succeeds. Failures are logged, not swallowed.
     * [onComplete] is called once the write is finished, with whether the value was confirmed
     * (the command worked and the file reads back the new value).
     */
    internal fun writeCtrlFile(file: String, newState: String, onComplete: ((Boolean) -> Unit)? = null) {
        val write = "echo \"$newState\" > $file && cat $file"
        val command = if (cfInitialized) {
            write
        } else {
            "mount -o rw,remount $file 2>/dev/null; chmod u+w $file 2>/dev/null; $write"
        }
        Shell.cmd(command).submit { result ->
            val written = result.out.lastOrNull()?.trim()
            var confirmed = false
            when {
                !result.isSuccess -> Log.e(
                    TAG, "Failed to write '$newState' to $file: " + result.err.joinToString(separator = " ")
                )
                else -> {
                    cfInitialized = true
                    if (written != newState) {
                        Log.e(TAG, "Wrote '$newState' to $file but it reads back '$written'")
                    } else {
                        confirmed = true
                    }
                }
            }
            onComplete?.invoke(confirmed)
        }
    }

    /**
     * Starts [service] in the foreground with the type that suits the Android version. The manifest
     * declares both types. Android 14 wants a type to be stated, and from Android 15 "dataSync"
     * services are cut off after 6 hours and can't be started from a boot receiver, so only
     * "specialUse" is used there. Older versions keep using "dataSync".
     */
    fun startForeground(service: Service, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            service.startForeground(
                id, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            service.startForeground(id, notification)
        }
    }

    /**
     * Starts [ForegroundService]. Plain startService() is tried first: it works while the app is in
     * the foreground and, unlike startForegroundService(), doesn't oblige the service to call
     * startForeground() within seconds (the app crashes if it is stopped again before it gets to).
     * From the background it throws, and startForegroundService() is used instead.
     */
    private fun startMainService(context: Context) {
        val intent = Intent(context, ForegroundService::class.java)
        try {
            context.startService(intent)
        } catch (e: IllegalStateException) {
            ContextCompat.startForegroundService(context, intent)
        }
    }

    /** False between boot and the first unlock, when credential-encrypted storage is unreadable. */
    fun isUserUnlocked(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return true
        }
        return (context.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked
    }

    /** Preferences that can be read before the first unlock, see [syncDirectBootSettings]. */
    @RequiresApi(Build.VERSION_CODES.N)
    fun getDirectBootPrefs(context: Context): SharedPreferences {
        return context.createDeviceProtectedStorageContext()
            .getSharedPreferences(Constants.DIRECT_BOOT_PREFS, Context.MODE_PRIVATE)
    }

    /**
     * Mirrors what [PreUnlockChargeService] needs to enforce the limit into device-protected
     * storage. The regular settings are credential-encrypted and unreadable until the first
     * unlock after a reboot. Called by [App] whenever any setting changes.
     */
    @RequiresApi(Build.VERSION_CODES.N)
    fun syncDirectBootSettings(context: Context) {
        if (!isUserUnlocked(context)) {
            return
        }
        val settings = getSettings(context)
        val limit = settings.getInt(LIMIT, Constants.DEFAULT_LIMIT_PC)
        getDirectBootPrefs(context).edit()
            .putBoolean(CHARGE_LIMIT_ENABLED, settings.getBoolean(CHARGE_LIMIT_ENABLED, false))
            .putString(FILE_KEY, getCtrlFileData(context))
            .putString(CHARGE_ON_KEY, getCtrlEnabledData(context))
            .putString(CHARGE_OFF_KEY, getCtrlDisabledData(context))
            .putInt(LIMIT, limit)
            .putInt(MIN, settings.getInt(MIN, limit - 2))
            .putBoolean(
                PrefsFragment.KEY_ENFORCE_CHARGE_LIMIT,
                getPrefs(context).getBoolean(PrefsFragment.KEY_ENFORCE_CHARGE_LIMIT, true)
            )
            .apply()
    }

    private var ctrlFiles: List<ControlFile>? = null
    fun getCtrlFiles(context: Context): List<ControlFile> {
        if (ctrlFiles == null) {
            try {
                val json = context.resources.openRawResource(R.raw.control_files)
                    .bufferedReader().use { it.readText() }
                val array = JSONArray(json)
                ctrlFiles = List(array.length()) { ControlFile(array.getJSONObject(it)) }
                    .sortedWith(compareBy({ it.order }, { it.issues }, { it.experimental }, { it.file }))
            } catch (e: Exception) {
                Log.wtf(context.javaClass.simpleName, e)
                return emptyList()
            }
        }
        return ctrlFiles!!
    }

    /** True once every control file has been validated, i.e. [validateCtrlFiles] would do nothing. */
    fun areCtrlFilesChecked(): Boolean = ctrlFiles?.all { it.isChecked } == true

    @WorkerThread
    fun validateCtrlFiles(context: Context) {
        for (cf in getCtrlFiles(context)) {
            cf.validate()
        }
    }

    fun setCtrlFile(context: Context, cf: ControlFile) {
        //This will immediately reset the current control file
        stopService(context)
        getPrefs(context)
            .edit().putString(PrefsFragment.KEY_CONTROL_FILE, cf.file).apply()
        getSettings(context)
            .edit().putString(FILE_KEY, cf.file)
            .putString(CHARGE_ON_KEY, cf.chargeOn)
            .putString(CHARGE_OFF_KEY, cf.chargeOff).apply()
        //Respawn the service if necessary
        startServiceIfLimitEnabled(context)
    }

    fun getBatteryLevel(batteryIntent: Intent): Int {
        val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)

        return if (level == -1 || scale == -1) {
            50
        } else {
            level * 100 / scale
        }
    }

    fun getBatteryInfo(context: Context, intent: Intent, useFahrenheit: Boolean): String {
        val batteryVoltage = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
        val batteryTemperature = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        return context.getString(
            if (useFahrenheit) R.string.battery_info_F else R.string.battery_info_C,
            batteryVoltage.toFloat() / 1000f,
            if (useFahrenheit) 32f + batteryTemperature * 1.8f / 10f else batteryTemperature / 10f
        )
    }

    //    @SuppressLint("PrivateApi")
    fun resetBatteryStats(context: Context) {
//        try {
//            // new technique for PureNexus-powered devices
//            val helperClass = Class.forName("com.android.internal.os.BatteryStatsHelper")
//            val constructor = helperClass.getConstructor(Context::class.java,
//                    Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
//            val instance = constructor.newInstance(context, false, false)
//            val createMethod = helperClass.getMethod("create", Bundle::class.javaPrimitiveType)
//            createMethod.invoke(instance, null)
//            val resetMethod = helperClass.getMethod("resetStatistics")
//            resetMethod.invoke(instance)
//            Toast.makeText(context, R.string.stats_reset_success, Toast.LENGTH_SHORT).show()
//        } catch (e: Exception) {
//            Log.i("New reset method failed", e.message, e)
        // On Exception, fall back to conventional method
        Shell.cmd("dumpsys batterystats --reset").submit {
            if (it.isSuccess) {
                Toast.makeText(context, R.string.stats_reset_success, Toast.LENGTH_SHORT).show()
            } else {
                Log.e(TAG, "Statistics reset failed")
            }
        }
//        }
    }

    fun setLimit(limit: Int, settings: SharedPreferences) {
        val max = settings.getInt(LIMIT, Constants.DEFAULT_LIMIT_PC)
        // calculate new recharge threshold from previous distance
        val min = (limit - (max - settings.getInt(MIN, max - 2))).coerceAtLeast(0)
        settings.edit().putInt(LIMIT, limit).putInt(MIN, min).apply()
    }

    /**
     * The new limit may arrive as a string (--es) or as an int (--ei). The type isn't known in
     * advance and the untyped getter is the only one that accepts both.
     */
    @Suppress("DEPRECATION")
    fun getLimitExtra(intent: Intent): Any? = intent.extras?.get(Intent.EXTRA_TEXT)

    fun handleLimitChange(context: Context, newLimit: Any?) {
        try {
            if (newLimit == null) {
                throw NumberFormatException("null")
            }
            val limit = if (newLimit is Number) {
                newLimit.toInt()
            } else {
                Integer.parseInt(newLimit.toString())
            }
            if (limit == Constants.MAX_ALLOWED_LIMIT_PC) {
                val settings = getSettings(context)
                stopService(context)
                settings.edit().putBoolean(CHARGE_LIMIT_ENABLED, false).apply()
            } else if (limit in Constants.MIN_ALLOWED_LIMIT_PC until Constants.MAX_ALLOWED_LIMIT_PC) {
                val settings = getSettings(context)
                // set the new limit
                setLimit(limit, settings)
                Toast.makeText(
                    context, context.getString(R.string.intent_limit_accepted, limit),
                    Toast.LENGTH_SHORT
                ).show()
                if (!settings.getBoolean(NOTIFICATION_LIVE, false)) {
                    settings.edit().putBoolean(CHARGE_LIMIT_ENABLED, true).apply()
                    startServiceIfLimitEnabled(context)
                }
            } else {
                throw NumberFormatException("Battery limit out of range!")
            }
        } catch (fe: NumberFormatException) {
            Toast.makeText(context, R.string.intent_limit_invalid, Toast.LENGTH_SHORT).show()
        }

    }

    fun startServiceIfLimitEnabled(context: Context) {
        if (!getSettings(context).getBoolean(CHARGE_LIMIT_ENABLED, false)) {
            return
        }
        if (getPrefs(context).getBoolean(PrefsFragment.KEY_DISABLE_AUTO_RECHARGE, false)) {
            changeState(context, CHARGE_ON)
        }
        Handler(Looper.getMainLooper()).postDelayed({
            startMainService(context)
            // display service enabled Toast message if not disabled in settings
            if (!getPrefs(context).getBoolean("hide_toast_on_service_changes", false)) {
                Toast.makeText(context, R.string.service_enabled, Toast.LENGTH_SHORT).show()
            }
        }, CHARGING_CHANGE_TOLERANCE_MS)
    }

    fun getPrefs(context: Context): SharedPreferences {
        return PreferenceManager.getDefaultSharedPreferences(context)
    }

    fun getSettings(context: Context): SharedPreferences {
        return context.getSharedPreferences(SETTINGS, 0)
    }

    fun stopService(context: Context, ignoreAutoReset: Boolean = true) {
        val wasServiceRunning = ForegroundService.isRunning
        if (ignoreAutoReset) {
            ForegroundService.ignoreAutoReset()
        }
        context.stopService(Intent(context, ForegroundService::class.java))
        if (!getPrefs(context).getBoolean(PrefsFragment.KEY_DISABLE_AUTO_RECHARGE, false)) {
            changeState(context, CHARGE_ON)
        }
        // display service disabled Toast message if not disabled in settings
        if (wasServiceRunning && !getPrefs(context).getBoolean("hide_toast_on_service_changes", false)) {
            Toast.makeText(context, R.string.service_disabled, Toast.LENGTH_SHORT).show()
        }
    }

    fun getCtrlFileData(context: Context): String {
        val settings = getSettings(context)
        val preferences = getPrefs(context)

        return if (preferences.getBoolean("custom_ctrl_file_data", false)) {
            // Custom Data Enabled
            settings.getString(Constants.SAVED_PATH_DATA, DEFAULT_FILE)!!
        } else {
            // Custom Data Disabled
            settings.getString(FILE_KEY, DEFAULT_FILE)!!
        }
    }

    fun getCtrlEnabledData(context: Context): String {
        val settings = getSettings(context)
        val preferences = getPrefs(context)

        return if (preferences.getBoolean("custom_ctrl_file_data", false)) {
            // Custom Data Enabled
            settings.getString(Constants.SAVED_ENABLED_DATA, DEFAULT_ENABLED)!!
        } else {
            // Custom Data Disabled
            settings.getString(CHARGE_ON_KEY, DEFAULT_ENABLED)!!
        }
    }

    fun getCtrlDisabledData(context: Context): String {
        val settings = getSettings(context)
        val preferences = getPrefs(context)

        return if (preferences.getBoolean("custom_ctrl_file_data", false)) {
            // Custom Data Enabled
            settings.getString(Constants.SAVED_DISABLED_DATA, DEFAULT_DISABLED)!!
        } else {
            // Custom Data Disabled
            settings.getString(CHARGE_OFF_KEY, DEFAULT_DISABLED)!!
        }
    }

    fun setTheme(activity: Activity, splashScreen: Boolean = false) {
        val preferences = getPrefs(activity)
        val getTheme = preferences.getString(PrefsFragment.KEY_THEME, Constants.LIGHT)
        var theme = if (splashScreen) R.style.AppTheme_Splash else R.style.AppTheme
        var nightMode = AppCompatDelegate.MODE_NIGHT_NO
        when (getTheme) {
            Constants.LIGHT -> {
                nightMode = AppCompatDelegate.MODE_NIGHT_NO
            }
            Constants.DARK -> {
                nightMode = AppCompatDelegate.MODE_NIGHT_YES
            }
            Constants.BLACK -> {
                nightMode = AppCompatDelegate.MODE_NIGHT_YES
                theme = if (splashScreen) R.style.AppTheme_Splash_Black else R.style.AppTheme_Black
            }
        }
        activity.setTheme(theme)
        AppCompatDelegate.setDefaultNightMode(nightMode)
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
    }

    /**
     * FUTURE provide customisability if required
     */
    fun getVoltageFile(): String {
        return Constants.DEFAULT_VOLTAGE_FILE
    }

    private var vfInitialized = false

    fun setVoltageThreshold(voltage: String?, onlyIfEnabled: Boolean, context: Context, handler: Handler?) {
        if (onlyIfEnabled && !getSettings(context).getBoolean(Constants.LIMIT_BY_VOLTAGE, false)) {
            return
        }

        val voltageThreshold = voltage ?: getSettings(context).getString(Constants.CUSTOM_VOLTAGE_LIMIT, null)

        if (voltageThreshold == null) {
            Log.e(TAG, "Custom Voltage Threshold not valid")
            return
        }

        val switchCommands: Array<String>
        val voltageFile = getVoltageFile()
        if (vfInitialized) {
            switchCommands = arrayOf("echo $voltageThreshold > $voltageFile")
        } else {
            vfInitialized = true
            switchCommands = arrayOf(
                "mount -o rw,remount $voltageFile", "chmod u+w $voltageFile",
                "echo $voltageThreshold > $voltageFile"
            )
        }

        Shell.cmd(switchCommands.joinToString(separator = " && ")).submit()
        getCurrentVoltageThresholdAsync(context, handler)
    }

    fun getCurrentVoltageThresholdAsync(context: Context, handler: Handler?) {
        val voltageFile = getVoltageFile()
        Shell.cmd("cat $voltageFile").submit {
            if (it.out.isEmpty()) return@submit
            val voltage = it.out[0]
            val sharedPrefs = getSettings(context)
            if (sharedPrefs.getString(Constants.DEFAULT_VOLTAGE_LIMIT, null) == null) {
                sharedPrefs.edit().putString(Constants.DEFAULT_VOLTAGE_LIMIT, voltage).apply()
            }
            if (handler == null) return@submit
            val msg = handler.obtainMessage(MainActivity.MSG_UPDATE_VOLTAGE_THRESHOLD)
            val bundle = Bundle()
            bundle.putString(MainActivity.VOLTAGE_THRESHOLD, voltage)
            msg.data = bundle
            handler.sendMessage(msg)
        }
    }

    /**
     * We assume the voltage is atleast 4 digits, and the first 4 digits make milli-Volts
     */
    fun isValidVoltageThreshold(newThreshold: String, currentThreshold: String): Boolean {
        if (newThreshold.length == currentThreshold.length && newThreshold.length > 3) {
            Log.i("copy: ", "outer")
            val voltage = newThreshold.substring(0, 4).toInt()
            val minVolThres = Constants.MIN_VOLTAGE_THRESHOLD_MV.toInt()
            val manVolThres = Constants.MAX_VOLTAGE_THRESHOLD_MV.toInt()
            if (voltage in minVolThres..manVolThres) {
                return true
            }
        }
        Log.i(TAG, "$newThreshold not valid. Current threshold: $currentThreshold")
        return false
    }

    // Copied from App Manager
    @SuppressLint("RestrictedApi")
    @Suppress("DEPRECATION")
    fun applyWindowInsetsAsPaddingNoTop(v: View) {
        doOnApplyWindowInsets(v) { view, insets, initialPadding ->
            if (!ViewCompat.getFitsSystemWindows(view)) {
                // Do not add padding if fitsSystemWindows is false
                return@doOnApplyWindowInsets insets
            }
            val top: Int = initialPadding.top
            val bottom: Int = initialPadding.bottom + insets.systemWindowInsetBottom
            val isRtl = ViewCompat.getLayoutDirection(view) == ViewCompat.LAYOUT_DIRECTION_RTL
            val systemWindowInsetLeft: Int = insets.systemWindowInsetLeft
            val systemWindowInsetRight: Int = insets.systemWindowInsetRight
            var start: Int = initialPadding.start
            var end: Int = initialPadding.end
            if (isRtl) {
                start += systemWindowInsetRight
                end += systemWindowInsetLeft
            } else {
                start += systemWindowInsetLeft
                end += systemWindowInsetRight
            }
            ViewCompat.setPaddingRelative(view, start, top, end, bottom)
            insets
        }
    }
}
