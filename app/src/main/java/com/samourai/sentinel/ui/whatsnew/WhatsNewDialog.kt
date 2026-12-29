package com.samourai.sentinel.ui.whatsnew

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.databinding.DialogWhatsNewBinding
import com.samourai.sentinel.ui.views.applyScreenshotPolicy

/**
 * #772: short notes for the installed version. Back, a tap outside,
 * and Got it all dismiss it. The release address is text the person
 * can copy. This dialog does not open a browser.
 */
class WhatsNewDialog : DialogFragment() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = true
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): android.app.Dialog {
        val builder = MaterialAlertDialogBuilder(requireContext())
        val binding = DialogWhatsNewBinding.inflate(layoutInflaterFrom(builder.context))
        bind(binding)
        return builder
            .setView(binding.root)
            .create()
            .also { dialog ->
                dialog.setCanceledOnTouchOutside(true)
            }
    }

    override fun onStart() {
        super.onStart()
        val window = dialog?.window
        val host = activity
        if (window != null && host != null) {
            // Touches land on this window, not the activity, so they
            // would otherwise never refresh the idle clock.
            forwardIdleTouches(window, host)
        }
        val secure = arguments?.getBoolean(ARG_SECURE) == true
        window?.applyScreenshotPolicy(secure)
    }

    override fun onCancel(dialog: DialogInterface) {
        // Recreating the activity dismisses the window without a choice.
        if (activity?.isChangingConfigurations == true) return
        remember()
        super.onCancel(dialog)
    }

    private fun bind(binding: DialogWhatsNewBinding) {
        val entries = arguments?.getStringArrayList(ARG_ENTRIES).orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !unsafeCopy(it) }
        ViewCompat.setAccessibilityHeading(binding.whatsNewTitle, true)
        val host = binding.root.context
        val list = binding.whatsNewEntryList
        entries.forEachIndexed { index, line ->
            list.addView(entryView(host, index, line))
        }
        ViewCompat.setAccessibilityDelegate(list, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.setCollectionInfo(
                    AccessibilityNodeInfoCompat.CollectionInfoCompat.obtain(
                        entries.size,
                        1,
                        false,
                    )
                )
            }
        })
        val address = arguments?.getString(ARG_ADDRESS).orEmpty()
        binding.whatsNewNotesAddress.text = address
        binding.whatsNewCopy.setOnClickListener { copyAddress(address) }
        binding.whatsNewDismiss.setOnClickListener {
            remember()
            dismiss()
        }
    }

    private fun entryView(host: Context, index: Int, line: String): TextView {
        return TextView(host).apply {
            text = "\u2022 $line"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(host.getColorCompat(R.color.text_primary))
            setPadding(0, if (index == 0) 0 else dp(host, 10), 0, 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.setCollectionItemInfo(
                        AccessibilityNodeInfoCompat.CollectionItemInfoCompat.obtain(
                            index,
                            1,
                            0,
                            1,
                            false,
                        )
                    )
                    // The bullet is visual. TalkBack reads the sentence.
                    info.contentDescription = line
                }
            })
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    private fun copyAddress(address: String) {
        if (address.isBlank()) return
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(
            whatsNewClip(getString(R.string.whats_new_clip_label), address)
        )
        Toast.makeText(requireContext(), R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
    }

    private fun remember() {
        val version = arguments?.getString(ARG_VERSION).orEmpty()
        WhatsNewStore(requireContext()).remember(version)
    }

    private fun layoutInflaterFrom(context: Context) =
        android.view.LayoutInflater.from(context)

    /**
     * The activity learns about touches on its own window. This dialog
     * is another window, so a press here has to ask the host to run the
     * same idle check.
     */
    private fun forwardIdleTouches(window: Window, host: android.app.Activity) {
        val original = window.callback ?: return
        window.callback = object : Window.Callback by original {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.action == MotionEvent.ACTION_DOWN) {
                    host.onUserInteraction()
                }
                return original.dispatchTouchEvent(event)
            }
        }
    }

    private fun dp(host: Context, value: Int): Int =
        (value * host.resources.displayMetrics.density).toInt()

    companion object {
        const val TAG = "whats_new"

        private const val ARG_VERSION = "version"
        private const val ARG_ENTRIES = "entries"
        private const val ARG_ADDRESS = "address"
        private const val ARG_SECURE = "secure"

        fun newInstance(
            version: String,
            entries: List<String>,
            address: String,
            secureWindow: Boolean,
        ): WhatsNewDialog = WhatsNewDialog().apply {
            arguments = Bundle().apply {
                putString(ARG_VERSION, version)
                putStringArrayList(ARG_ENTRIES, ArrayList(entries))
                putString(ARG_ADDRESS, address)
                putBoolean(ARG_SECURE, secureWindow)
            }
        }
    }
}

private fun Context.getColorCompat(color: Int): Int =
    androidx.core.content.ContextCompat.getColor(this, color)

/**
 * The release address is public, but a clipboard preview would still
 * put it on screen over the lock screen. Android 13 and later hide a
 * clip that is marked sensitive. Older releases have no such flag.
 */
internal fun whatsNewClip(label: String, text: String, sdkInt: Int = Build.VERSION.SDK_INT): ClipData {
    val clip = ClipData.newPlainText(label, text)
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return clip
}
