package io.github.muntashirakon.bcl

import android.app.Application
import android.content.SharedPreferences
import android.os.Build
import com.google.android.material.color.DynamicColors
import com.topjohnwu.superuser.Shell

class App: Application() {
    // Held in a field: SharedPreferences only keeps listeners weakly.
    private val directBootSync = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            Utils.syncDirectBootSettings(this)
        }
    }

    init {
        Shell.enableVerboseLogging = BuildConfig.DEBUG
        Shell.setDefaultBuilder(
            Shell.Builder.create()
            .setFlags(Shell.FLAG_MOUNT_MASTER)
            .setTimeout(10))
    }

    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)

        // This class is also instantiated during direct boot (see PreUnlockChargeService), when the
        // settings can't be read yet. Keep the direct boot mirror current once they can.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && Utils.isUserUnlocked(this)) {
            Utils.syncDirectBootSettings(this)
            Utils.getSettings(this).registerOnSharedPreferenceChangeListener(directBootSync)
            Utils.getPrefs(this).registerOnSharedPreferenceChangeListener(directBootSync)
        }
    }
}
