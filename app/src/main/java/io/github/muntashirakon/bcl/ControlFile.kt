package io.github.muntashirakon.bcl

import androidx.annotation.WorkerThread
import com.topjohnwu.superuser.Shell
import org.json.JSONObject

/**
 * Created by Michael on 31.03.2017.
 *
 * A known control file, parsed from res/raw/control_files.json.
 *
 * file, chargeOn and chargeOff are required: without them the entry can't work. The rest is
 * cosmetic or has a default.
 */
class ControlFile(json: JSONObject) {

    val file: String = json.getString("file")
    val label: String = json.optString("label", "")
    val details: String = json.optString("details", "")
    val chargeOn: String = json.getString("chargeOn")
    val chargeOff: String = json.getString("chargeOff")
    val experimental: Boolean = json.optBoolean("experimental", false)
    val order: Int = json.optInt("order", 0)
    val issues: Boolean = json.optBoolean("issues", false)
    private var checked = false
    private var valid = false

    val isChecked: Boolean
        get() = checked

    val isValid: Boolean
        get() {
            if (!checked) {
                throw RuntimeException("Tried to check unvalidated ControlFile")
            }
            return valid
        }

    @WorkerThread
    fun validate() {
        if (!checked) {
            valid = Shell.cmd("test -e $file").exec().isSuccess
            checked = true
        }
    }

}
