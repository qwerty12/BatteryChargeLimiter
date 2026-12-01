package io.github.muntashirakon.bcl.settings

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.FrameLayout
import android.widget.ProgressBar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.muntashirakon.bcl.Utils

object CtrlFileHelper {

    fun validateFiles(context: Context, callback: Runnable?) {
        if (Utils.areCtrlFilesChecked()) {
            callback?.run()
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val padding = (24 * context.resources.displayMetrics.density).toInt()
        val spinner = FrameLayout(context).apply {
            setPadding(padding, padding, padding, padding)
            addView(ProgressBar(context).apply { isIndeterminate = true })
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setMessage("Checking control file data, please wait...")
            .setView(spinner)
            .setCancelable(false)
            .show()
        Utils.executor.submit {
            Utils.validateCtrlFiles(context)
            handler.post {
                dialog.dismiss()
                callback?.run()
            }
        }
    }

}
