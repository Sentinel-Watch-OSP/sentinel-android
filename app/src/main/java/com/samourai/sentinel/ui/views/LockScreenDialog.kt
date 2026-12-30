package com.samourai.sentinel.ui.views

import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.transition.ChangeBounds
import android.transition.TransitionManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.PinAttemptThrottle
import com.samourai.sentinel.core.access.PrefsPinAttemptStore
import com.samourai.sentinel.databinding.FragmentLockScreenBinding
import com.samourai.sentinel.ui.utils.PrefsUtil
import org.koin.java.KoinJavaComponent.inject


/**
 * sentinel-android
 *
 * @author Sarath
 */

/**
 * #210: the prompt text travels in `arguments` instead of a constructor
 * field, so a recreated dialog keeps its prompt.
 * #220: the pin itself never travels in `arguments` (that bundle is saved).
 * The check button posts it once, through [ARG_REQUEST_KEY], to whoever
 * re-registered a listener. A restored pad has an empty digit buffer;
 * the user types again. [setOnPinEntered] remains only for a caller that
 * still uses the message-only constructor — none of the #220 flows do.
 * FLAG_SECURE is set on the host activity's window for the whole
 * time the pad is showing, so the PIN cannot be screenshotted even
 * when Disable Screenshots is off. The pad is added into the
 * activity content (not shown as its own dialog), so onDismiss does
 * not run when it leaves. onDestroyView puts the host window back
 * to the setting: kept when the setting is on, cleared when it is off.
 */
class LockScreenDialog() : DialogFragment() {

    private val lockScreenMessage: String
        get() = arguments?.getString(ARG_MESSAGE) ?: ""

    private val requestKey: String
        get() = arguments?.getString(ARG_REQUEST_KEY) ?: ""

    /** #220: set / remove / confirm / unlock / import / gate. Not a secret. */
    val purpose: String
        get() = arguments?.getString(ARG_PURPOSE) ?: ""

    /** #210 bridge for the pre-#210 `LockScreenDialog(lockScreenMessage)` shape. */
    constructor(lockScreenMessage: String) : this() {
        arguments = (arguments ?: Bundle()).apply { putString(ARG_MESSAGE, lockScreenMessage) }
    }

    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java)
    /** #787: overwritten on backspace and clear, not only shortened. */
    private val userInput = PinBuffer()
    private var strPassphrase = ""
    private var onConfirm: ((String) -> Unit)? = null
    private lateinit var touchInterceptor: View

    /** #415: the prompt slot's color before any advisory is swapped in. */
    private var promptDefaultColor = 0

    /** #415: true while the prompt slot shows the wrong-PIN advisory. */
    private var advisoryShowing = false

    /** #791: true while the pad refuses input because of a wrong-PIN wait. */
    private var lockoutActive = false

    /** #791: the one-second countdown while [lockoutActive]. */
    private var lockoutTick: Runnable? = null

    private var _binding: FragmentLockScreenBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
    ): View? {
        _binding = FragmentLockScreenBinding.inflate(inflater, container, false)
        val view = binding.root
        touchInterceptor = view.findViewById(R.id.touch_interceptor)
        touchInterceptor.setOnTouchListener { _, _ ->
            // Consume all touch events on the touch interceptor
            true
        }
        return view
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // #565: the pad is added into the Activity content, so the
        // host window is the one overlays can cover. Hide them while
        // the pad is showing (unlock, set, confirm, remove, export
        // erase, import PIN).
        requireActivity().window.acquireHideUntrustedOverlays(this)
        binding.pinEntryView.setConfirmClickListener {
            // #791: a confirm while locked is refused; the ticker owns the prompt.
            if (lockoutActive) {
                refreshLockout()
                return@setConfirmClickListener
            }
            val chars = userInput.copyChars()
            userInput.clear()
            // The digits are taken. Clear the mask and the keypad length
            // so a later try starts empty instead of hiding the check
            // button behind a length that was already used.
            binding.pinEntryMaskLayout.removeAllViews()
            binding.pinEntryView.removeUserInput()
            binding.pinEntryView.hideCheckButton()
            val key = requestKey
            if (purpose == PURPOSE_UNLOCK) {
                // Unlock is the only pad that uses the handoff. The
                // listener takes this array and wipes it. Gate, set,
                // confirm, remove, and import put the PIN in the result.
                PinHandoff.offer(chars)
                chars.fill('\u0000')
                if (key.isNotEmpty()) {
                    parentFragmentManager.setFragmentResult(key, Bundle())
                }
            } else if (key.isNotEmpty()) {
                val pin = String(chars)
                chars.fill('\u0000')
                parentFragmentManager.setFragmentResult(
                    key,
                    Bundle().apply { putString(RESULT_PIN, pin) }
                )
            } else {
                val pin = String(chars)
                chars.fill('\u0000')
                onConfirm?.invoke(pin)
            }
        }
        binding.lockScreenText.text = lockScreenMessage
        promptDefaultColor = binding.lockScreenText.currentTextColor
        prefsUtil.scramblePin?.let { binding.pinEntryView.setScramble(it) }
        prefsUtil.haptics?.let { binding.pinEntryView.isHapticFeedbackEnabled = it }
        binding.pinEntryView.setEntryListener { key, _ ->
            // #791: digits are refused while the wait runs.
            if (lockoutActive) {
                refreshLockout()
                return@setEntryListener
            }
            restorePromptAfterAdvisory()
            if (userInput.length <= AccessFactory.MAX_PIN_LENGTH - 1) {
                hapticFeedBack()
                if (key.isNotEmpty()) userInput.append(key[0])
                if (userInput.length >= AccessFactory.MIN_PIN_LENGTH) {
                    binding.pinEntryView.showCheckButton()
                } else {
                    binding.pinEntryView.hideCheckButton()
                }
                setPinMaskView()
            }
        }
        binding.pinEntryView.setClearListener { clearType ->
            // #791: backspace and clear are refused while the wait runs.
            if (lockoutActive) {
                refreshLockout()
                return@setClearListener
            }
            restorePromptAfterAdvisory()
            if (clearType === PinEntryView.KeyClearTypes.CLEAR) {
                userInput.backspace()
                if (userInput.length >= AccessFactory.MIN_PIN_LENGTH) {
                    binding.pinEntryView.showCheckButton()
                } else {
                    binding.pinEntryView.hideCheckButton()
                }
            } else {
                strPassphrase = ""
                userInput.clear()
                binding.pinEntryMaskLayout.removeAllViews()
                binding.pinEntryView.hideCheckButton()
            }
            setPinMaskView()
        }
        // #791: a pad opened during a wait starts in it.
        refreshLockout()
    }

    override fun onDestroyView() {
        // Digits typed and not yet confirmed must not wait for GC.
        userInput.clear()
        stopLockoutTick()
        restoreHostWindowProtections()
        super.onDestroyView()
    }

    /**
     * #511 / #565: the pad added FLAG_SECURE and hide-overlays to the
     * host window. Another pad still on screen (the set/confirm stack)
     * keeps both. Hide-overlays is refcounted so Import / Broadcast /
     * Send, which also acquire the host window, are not cleared when
     * the pad leaves. FLAG_SECURE otherwise goes back to Disable
     * Screenshots, or stays while Hide as Tasks is on.
     */
    private fun restoreHostWindowProtections() {
        val host = activity ?: return
        host.window.releaseHideUntrustedOverlays(this)
        if (host.hasShowingLockScreen(except = this)) return
        host.window.applyScreenshotPolicy(screenshotsBlocked(prefsUtil.displaySecure, prefsUtil.hideAsTasks))
    }

    fun setOnPinEntered(callback: ((String) -> Unit)) {
        this.onConfirm = callback
    }

    private fun hapticFeedBack() {
        if(binding.pinEntryView.isHapticFeedbackEnabled) {
            val vibrator = context?.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(44, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vibrator.vibrate(44)
            }
        }
    }

    private fun setPinMaskView() {
        if (userInput.length > binding.pinEntryMaskLayout.childCount && userInput.isNotEmpty()) {
            val image = ImageView(requireContext())
            image.setImageDrawable(ContextCompat.getDrawable(requireContext(), R.drawable.circle_dot_white))
            image.drawable.setColorFilter(Color.WHITE, PorterDuff.Mode.ADD)
            val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.setMargins(8, 0, 8, 0)
            TransitionManager.beginDelayedTransition(binding.pinEntryMaskLayout, ChangeBounds().setDuration(50))
            binding.pinEntryMaskLayout.addView(image, params)
        } else {
            if (binding.pinEntryMaskLayout.childCount != 0) {
                TransitionManager.beginDelayedTransition(binding.pinEntryMaskLayout, ChangeBounds().setDuration(200))
                binding.pinEntryMaskLayout.removeViewAt(binding.pinEntryMaskLayout.childCount - 1)
            }
        }

    }

    /** #415: any interaction with the pad returns the prompt slot to its message. */
    private fun restorePromptAfterAdvisory() {
        if (!advisoryShowing) return
        binding.lockScreenText.text = lockScreenMessage
        binding.lockScreenText.setTextColor(promptDefaultColor)
        advisoryShowing = false
    }

    /**
     * #415: a rejected entry now answers visibly - the confirm slot flashes
     * a red cross, and on the pads whose purpose is checking a stored PIN
     * (unlock, gate, remove, import) the prompt slot swaps to a red
     * "Incorrect PIN" advisory. The set/confirm flow keeps its own mismatch
     * toast, so it gets the cross only. The old shake is gone with good reason: it
     * animated the mask lane after removing its children, so it never
     * rendered a single pixel.
     */
    fun showError() {
        binding.pinEntryMaskLayout.removeAllViews()
        binding.pinEntryView.removeUserInput()
        userInput.clear()
        binding.pinEntryView.hideCheckButton()
        binding.pinEntryView.flashErrorCross()
        if (purpose == PURPOSE_UNLOCK || purpose == PURPOSE_GATE ||
            purpose == PURPOSE_REMOVE || purpose == PURPOSE_IMPORT
        ) {
            binding.lockScreenText.text = getString(R.string.pin_incorrect)
            binding.lockScreenText.setTextColor(ContextCompat.getColor(requireContext(), R.color.red))
            advisoryShowing = true
        }
        // #791: a wrong PIN that crossed the limit swaps to the wait state.
        refreshLockout()
    }

    /**
     * #528: the vault-unavailable arm. The PIN was never judged, so
     * the wrong-PIN cross stays hidden. [message] is shown in red in
     * the prompt slot (the toast repeats it). The next key restores
     * the original prompt.
     */
    fun resetPad(message: String) {
        binding.pinEntryMaskLayout.removeAllViews()
        binding.pinEntryView.removeUserInput()
        userInput.clear()
        binding.pinEntryView.hideCheckButton()
        binding.lockScreenText.text = message
        binding.lockScreenText.setTextColor(ContextCompat.getColor(requireContext(), R.color.red))
        advisoryShowing = true
        // #791: a throttled verdict keeps the pad in the wait state.
        refreshLockout()
    }

    /**
     * #791: enters or refreshes the wait state from the stored lockout.
     * While locked the pad clears any typed digits, hides the check
     * button, shows the remaining seconds in red, and re-checks once a
     * second until the wait expires.
     */
    private fun refreshLockout() {
        // #791: only the pads that check the device PIN share its wait.
        // Import checks an imported backup's own PIN, and set/confirm
        // choose a new PIN, so a device lockout must not block them.
        if (!enforcesLockout()) return
        val remaining = throttle().remainingLockoutMs()
        if (remaining <= 0L) {
            if (lockoutActive) {
                lockoutActive = false
                stopLockoutTick()
                binding.lockScreenText.text = lockScreenMessage
                binding.lockScreenText.setTextColor(promptDefaultColor)
                advisoryShowing = false
            }
            return
        }
        lockoutActive = true
        binding.pinEntryMaskLayout.removeAllViews()
        binding.pinEntryView.removeUserInput()
        userInput.clear()
        binding.pinEntryView.hideCheckButton()
        val seconds = (remaining + 999L) / 1000L
        binding.lockScreenText.text = getString(R.string.pin_throttled, seconds)
        binding.lockScreenText.setTextColor(ContextCompat.getColor(requireContext(), R.color.red))
        advisoryShowing = true
        scheduleLockoutTick()
    }

    private fun scheduleLockoutTick() {
        val root = _binding?.root ?: return
        stopLockoutTick()
        val tick = Runnable { refreshLockout() }
        lockoutTick = tick
        root.postDelayed(tick, LOCKOUT_TICK_MS)
    }

    private fun stopLockoutTick() {
        lockoutTick?.let { _binding?.root?.removeCallbacks(it) }
        lockoutTick = null
    }

    private fun enforcesLockout(): Boolean =
        purpose == PURPOSE_UNLOCK || purpose == PURPOSE_GATE || purpose == PURPOSE_REMOVE

    private fun throttle(): PinAttemptThrottle =
        PinAttemptThrottle(
            PrefsPinAttemptStore(prefsUtil),
            lockoutNowForTest ?: { PinAttemptThrottle.monotonicNowMs() }
        )

    companion object {
        const val ARG_MESSAGE = "lock_screen_dialog_arg_message"
        const val ARG_REQUEST_KEY = "lock_screen_dialog_arg_request_key"
        const val ARG_PURPOSE = "lock_screen_dialog_arg_purpose"
        const val RESULT_PIN = "lock_screen_dialog_result_pin"

        const val PURPOSE_UNLOCK = "unlock"
        const val PURPOSE_SET = "set"
        const val PURPOSE_REMOVE = "remove"
        const val PURPOSE_CONFIRM = "confirm"
        const val PURPOSE_IMPORT = "import"

        /** Settings actions that check the current PIN, then run. */
        const val PURPOSE_GATE = "gate"

        /** #791: injectable clock for the wait countdown. Null uses the monotonic clock. */
        internal var lockoutNowForTest: (() -> Long)? = null

        private const val LOCKOUT_TICK_MS = 1_000L

        fun newInstance(message: String, requestKey: String, purpose: String): LockScreenDialog =
            LockScreenDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_MESSAGE, message)
                    putString(ARG_REQUEST_KEY, requestKey)
                    putString(ARG_PURPOSE, purpose)
                }
            }
    }
}
