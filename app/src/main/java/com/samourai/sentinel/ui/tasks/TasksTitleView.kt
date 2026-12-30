package com.samourai.sentinel.ui.tasks

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.accessibility.AccessibilityManager
import androidx.appcompat.widget.AppCompatTextView

/**
 * The "Tasks" heading in the top app bar, and the only way into the
 * wallet from the Tasks screen. Touches and accessibility click actions
 * both arrive in [performClick], so they count toward the same taps.
 *
 * There is no feedback on a tap: no background (so no ripple or pressed
 * state), no click sound and no haptic.
 */
class TasksTitleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle,
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val gesture = LaunchGesture()

    /** Called once on the matching tap. */
    var onLaunch: (() -> Unit)? = null

    /** Monotonic clock; replaced in tests. */
    internal var clock: () -> Long = { SystemClock.uptimeMillis() }

    /** Whether a screen reader or switch access is on; replaced in tests. */
    internal var assistedInput: () -> Boolean = { isAssistedInputOn(context) }

    init {
        background = null
        isClickable = true
        isFocusable = true
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
    }

    override fun performClick(): Boolean {
        // super runs the accessibility click event; sound effects are off.
        super.performClick()
        if (gesture.onTap(clock(), LaunchGesture.windowFor(assistedInput()))) {
            onLaunch?.invoke()
        }
        return true
    }

    /** Drops a run in progress. Called when the screen pauses. */
    fun resetGesture() {
        gesture.reset()
    }

    companion object {
        private const val ASSISTIVE_FEEDBACK = AccessibilityServiceInfo.FEEDBACK_SPOKEN or
            AccessibilityServiceInfo.FEEDBACK_BRAILLE or
            AccessibilityServiceInfo.FEEDBACK_GENERIC

        /**
         * True with TalkBack (touch exploration) or any enabled service
         * that gives spoken, braille or generic feedback, which is how
         * switch access reports itself.
         */
        fun isAssistedInputOn(context: Context): Boolean {
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
            if (!manager.isEnabled) return false
            if (manager.isTouchExplorationEnabled) return true
            return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .orEmpty()
                .any { (it.feedbackType and ASSISTIVE_FEEDBACK) != 0 }
        }
    }
}
