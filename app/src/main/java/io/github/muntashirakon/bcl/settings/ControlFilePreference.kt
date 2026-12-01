package io.github.muntashirakon.bcl.settings

import android.content.Context
import android.util.AttributeSet
import androidx.annotation.Keep
import androidx.preference.DialogPreference

@Keep
class ControlFilePreference(context: Context, attrs: AttributeSet?) : DialogPreference(context, attrs) {

    init {
        positiveButtonText = null
    }

    /**
     * Read from the preferences every time: Utils.setCtrlFile() writes the new value straight to
     * SharedPreferences, so a copy cached when the preference was attached goes stale.
     */
    fun getCurrentControlFile(): String {
        return getPersistedString("")
    }
}
