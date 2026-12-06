package com.samourai.sentinel.ui.electrum

import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.electrum.ElectrumEndpoint
import com.samourai.sentinel.electrum.ElectrumServerChoice
import com.samourai.sentinel.electrum.chooseElectrumServer
import com.samourai.sentinel.electrum.shortElectrumLabel
import com.samourai.sentinel.ui.utils.PrefsUtil

/**
 * The Electrum server row in Settings, Network, and its editor. The row shows
 * which server Deep Scan will use and where it came from; the editor sets or
 * clears the user's own.
 */
object ElectrumServerDialog {

    /** The row's status line. [dojoPaired] picks the wording when there is no server. */
    fun statusText(context: Context, prefsUtil: PrefsUtil, dojoPaired: Boolean): String {
        val choice = chooseElectrumServer(prefsUtil.customElectrumUrl, prefsUtil.dojoElectrumUrl)
            ?: return context.getString(
                if (dojoPaired) R.string.electrum_row_none else R.string.electrum_row_unpaired
            )
        val label = shortElectrumLabel(choice.endpoint)
        return when (choice.source) {
            ElectrumServerChoice.Source.CUSTOM -> context.getString(R.string.electrum_row_custom, label)
            ElectrumServerChoice.Source.DOJO -> context.getString(R.string.electrum_row_from_dojo, label)
        }
    }

    fun show(context: Context, prefsUtil: PrefsUtil, onChanged: () -> Unit) {
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(ElectrumEndpoint.parse(prefsUtil.customElectrumUrl)?.toString().orEmpty())
            setSelection(text.length)
            hint = context.getString(R.string.electrum_editor_hint)
        }
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.electrum_row_title)
            .setMessage(R.string.electrum_editor_message)
            .setView(container)
            .setPositiveButton(R.string.electrum_editor_save, null)
            .setNeutralButton(R.string.electrum_editor_use_dojo, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) {
                    prefsUtil.customElectrumUrl = null
                } else {
                    val endpoint = ElectrumEndpoint.parse(text)
                    if (endpoint == null) {
                        input.error = context.getString(R.string.electrum_editor_invalid)
                        input.requestFocus()
                        return@setOnClickListener
                    }
                    prefsUtil.customElectrumUrl = endpoint.toString()
                }
                dialog.dismiss()
                onChanged()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                prefsUtil.customElectrumUrl = null
                dialog.dismiss()
                onChanged()
            }
        }
        dialog.show()
    }
}
