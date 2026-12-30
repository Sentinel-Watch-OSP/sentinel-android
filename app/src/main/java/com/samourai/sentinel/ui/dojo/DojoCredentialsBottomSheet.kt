package com.samourai.sentinel.ui.dojo

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.imageview.ShapeableImageView
import com.google.zxing.BarcodeFormat
import com.google.zxing.WriterException
import com.google.zxing.client.android.Contents
import com.google.zxing.client.android.encode.QRCodeEncoder
import com.samourai.sentinel.R
import com.samourai.sentinel.core.DojoContact
import com.samourai.sentinel.core.DojoLastErrorFormat
import com.samourai.sentinel.core.DojoReachability
import com.samourai.sentinel.core.DojoReportedVersion
import com.samourai.sentinel.helpers.JsonSource
import com.samourai.sentinel.helpers.SafeJson
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.GenericBottomSheet
import com.samourai.sentinel.ui.views.keepScreenshotsBlocked
import org.json.JSONObject
import org.koin.java.KoinJavaComponent.inject
import timber.log.Timber

/**
 * Displays the pairing credentials for the currently connected Dojo.
 *
 * Shows a QR of the full pairing payload (so another device can be paired) plus
 * the individual fields as selectable text.
 *
 * #511: the payload embeds the node's API key. This window blocks
 * screenshots whatever Disable Screenshots says. The flag is set on
 * this sheet's own dialog window and is not applied to the host
 * activity, so closing the sheet leaves other screens on the setting.
 */
class DojoCredentialsBottomSheet : GenericBottomSheet() {

    override fun onCreate(savedInstanceState: Bundle?) {
        // A restore can replay arguments saved when this sheet still
        // followed the setting. The payload, QR, and API key stay
        // secure either way, including that replay.
        val args = arguments ?: Bundle().also { arguments = it }
        args.putBoolean(GenericBottomSheet.ARG_SECURE, true)
        super.onCreate(savedInstanceState)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return super.onCreateDialog(savedInstanceState).also { created ->
            created.window?.keepScreenshotsBlocked()
        }
    }

    private val dojoUtility: DojoUtility by inject(DojoUtility::class.java)
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)

    /**
     * #782. Re-reads [DojoReachability.lastError] when contact changes,
     * including a success that clears it. The posted runnable drops
     * the update once the view is gone.
     */
    private val lastErrorListener: (DojoContact) -> Unit = {
        view?.post {
            val shown = view ?: return@post
            renderLastError(shown)
        }
    }

    override fun getTheme(): Int = R.style.AppTheme_BottomSheet_Theme

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_dojo_credentials_bottomsheet, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.keepScreenshotsBlocked()

        val toolbar = view.findViewById<MaterialToolbar>(R.id.dojoCredentialsToolbar)
        val qrImage = view.findViewById<ShapeableImageView>(R.id.dojoPairingQr)
        val urlValue = view.findViewById<TextView>(R.id.dojoUrlValue)
        val apiKeyValue = view.findViewById<TextView>(R.id.dojoApiKeyValue)
        val typeValue = view.findViewById<TextView>(R.id.dojoTypeValue)
        val versionValue = view.findViewById<TextView>(R.id.dojoVersionValue)
        val payloadValue = view.findViewById<TextView>(R.id.dojoPayloadValue)
        val copyPayloadButton = view.findViewById<MaterialButton>(R.id.dojoCopyPayloadButton)
        val copyApiKeyButton = view.findViewById<MaterialButton>(R.id.dojoCopyApiKeyButton)

        dialog?.window?.navigationBarColor =
            ContextCompat.getColor(requireContext(), R.color.grey_homeActivity)

        toolbar.setNavigationOnClickListener { dismiss() }

        renderDirectoryHeader(view, dojoUtility.getPairing()?.url)

        val rawPayload = dojoUtility.exportDojoPayload()
        if (rawPayload.isNullOrBlank()) {
            // Should not happen (the entry point is hidden when no Dojo is paired),
            // but fail visibly rather than showing a screen of empty fields.
            Toast.makeText(
                requireContext(),
                getString(R.string.dojo_pairing_details_unavailable),
                Toast.LENGTH_SHORT
            ).show()
            dismiss()
            return
        }

        val pairing = dojoUtility.getPairing()
        urlValue.text = pairing?.url.orPlaceholder()
        apiKeyValue.text = pairing?.apikey.orPlaceholder()
        typeValue.text = pairing?.type.orPlaceholder()
        // The version the Dojo itself reports; the pairing code's only
        // until the Dojo has first answered (DojoReportedVersion).
        versionValue.text = DojoReportedVersion.display(
            prefsUtil.dojoReportedVersion, pairing?.version,
        ).orPlaceholder()

        // Pretty-print so the payload is readable rather than one long line.
        payloadValue.text = prettyPrint(rawPayload)

        renderQr(qrImage, rawPayload)

        copyPayloadButton.setOnClickListener {
            copyToClipboard("Dojo pairing payload", rawPayload)
        }

        copyApiKeyButton.setOnClickListener {
            val key = pairing?.apikey
            if (key.isNullOrBlank()) {
                Toast.makeText(requireContext(), getString(R.string.no_api_key_found), Toast.LENGTH_SHORT).show()
            } else {
                copyToClipboard("Dojo API key", key)
            }
        }

        view.findViewById<MaterialButton>(R.id.dojoCopyLastErrorButton).setOnClickListener {
            // The redacted line only. Not the exception, and not the payload.
            val line = DojoLastErrorFormat.line(DojoReachability.lastError) ?: return@setOnClickListener
            copyToClipboard(getString(R.string.dojo_last_error_label), line)
        }
        renderLastError(view)
        DojoReachability.subscribe(lastErrorListener)
    }

    override fun onDestroyView() {
        DojoReachability.unsubscribe(lastErrorListener)
        super.onDestroyView()
    }

    /** "None" once the next contact succeeds. Copy stays hidden then. */
    private fun renderLastError(view: View) {
        val value = view.findViewById<TextView>(R.id.dojoLastErrorValue)
        val copy = view.findViewById<View>(R.id.dojoCopyLastErrorButton)
        val line = DojoLastErrorFormat.line(DojoReachability.lastError)
        if (line == null) {
            value.text = getString(R.string.dojo_last_error_none)
            copy.visibility = View.GONE
        } else {
            value.text = line
            copy.visibility = View.VISIBLE
        }
    }

    /**
     * Shows the Dojo Bay directory name + country flag for the connected
     * Dojo, if this pairing came from the directory and the snapshot still
     * matches the paired URL. Hidden otherwise - never shows a stale label.
     */
    private fun renderDirectoryHeader(view: View, pairingUrl: String?) {
        val header = view.findViewById<View>(R.id.dojoDirectoryHeader)
        val flag = view.findViewById<TextView>(R.id.dojoDirectoryFlag)
        val name = view.findViewById<TextView>(R.id.dojoDirectoryName)
        val savedUrl = prefsUtil.dojoDisplayUrl
        val displayName = prefsUtil.dojoDisplayName
        val displayFlag = prefsUtil.dojoDisplayFlag
        if (pairingUrl == null || savedUrl != pairingUrl ||
            (displayName == null && displayFlag == null)) {
            // Manual pairing, re-pair elsewhere, or restored payload without
            // directory metadata: no header rather than a blank or stale one.
            header.visibility = View.GONE
            return
        }
        name.text = displayName ?: getString(R.string.dojo_unnamed)
        if (displayFlag != null) {
            flag.text = displayFlag
            flag.visibility = View.VISIBLE
        } else {
            flag.visibility = View.GONE
        }
        header.visibility = View.VISIBLE
    }

    private fun String?.orPlaceholder(): String =
        if (this.isNullOrBlank()) "—" else this

    private fun prettyPrint(raw: String): String = try {
        // #555: the stored pairing is untrusted; SafeJson caps depth
        // and value count before org.json runs.
        SafeJson.parseObject(raw, JsonSource.LOCAL).toString(2)
    } catch (e: Exception) {
        Timber.e(e, "Could not pretty-print Dojo payload")
        raw
    }

    private fun copyToClipboard(label: String, value: String) {
        val clipboard =
            requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(requireContext(), R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
    }

    private fun renderQr(target: ShapeableImageView, payload: String) {
        val radius = resources.getDimension(R.dimen.spacing_large)
        var bitmap: Bitmap? = null
        try {
            bitmap = QRCodeEncoder(
                payload,
                null,
                Contents.Type.TEXT,
                BarcodeFormat.QR_CODE.toString(),
                500
            ).encodeAsBitmap()
        } catch (e: WriterException) {
            Timber.e(e, "Could not encode Dojo pairing QR")
        }

        if (bitmap == null) {
            target.visibility = View.GONE
            Toast.makeText(
                requireContext(),
                getString(R.string.dojo_qr_render_failed),
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        target.shapeAppearanceModel = target.shapeAppearanceModel
            .toBuilder()
            .setAllCornerSizes(radius)
            .build()
        target.setImageBitmap(bitmap)
    }
}
