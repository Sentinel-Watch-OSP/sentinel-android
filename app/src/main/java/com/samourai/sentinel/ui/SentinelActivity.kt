package com.samourai.sentinel.ui

import android.Manifest
import android.content.Intent
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.samourai.sentinel.R
import com.samourai.sentinel.core.access.AccessFactory
import com.samourai.sentinel.core.access.IdleSecretWatch
import com.samourai.sentinel.core.access.lockIdleSecrets
import com.samourai.sentinel.core.access.shouldDisplayWalletSurface
import java.lang.ref.WeakReference
import com.samourai.sentinel.ui.fragments.AddNewPubKeyBottomSheet
import com.samourai.sentinel.ui.utils.PrefsUtil
import com.samourai.sentinel.ui.views.applyScreenshotPolicy
import com.samourai.sentinel.ui.views.hasShowingLockScreen
import com.samourai.sentinel.ui.views.screenshotsBlocked
import com.samourai.sentinel.ui.whatsnew.WhatsNew
import com.samourai.sentinel.ui.views.swipeLayout.SwipeBackLayout
import com.samourai.sentinel.ui.views.swipeLayout.app.SwipeBackActivityBase
import com.samourai.sentinel.ui.views.swipeLayout.app.SwipeBackActivityHelper
import org.koin.java.KoinJavaComponent.inject
import kotlin.math.roundToInt

/**
 * #300. A process Android restored onto a screen other than the lock
 * has not been admitted yet. The screen must not run.
 */
internal fun shouldBounceUnadmittedSession(sessionAdmitted: Boolean): Boolean =
    !sessionAdmitted

/** #290: a touch that finds the window expired must lock, not just fail to refresh. */
internal fun shouldRelockOnInteraction(refreshed: Boolean): Boolean = !refreshed

/**
 * #290: fragments that start hardware (the camera scanners) from their
 * own onResume ask this first. True while the hosting activity is
 * locked in place; they resume again once the PIN returns.
 */
internal fun androidx.fragment.app.Fragment.isHostSessionLocked(): Boolean =
    (activity as? SentinelActivity)?.relocking == true

open class SentinelActivity : AppCompatActivity(), SwipeBackActivityBase {

    private val accessFactory: AccessFactory by inject(AccessFactory::class.java);
    private val prefsUtil: PrefsUtil by inject(PrefsUtil::class.java);
    private val displayMetrics: DisplayMetrics by lazy { resources.displayMetrics }
    private lateinit var mHelper: SwipeBackActivityHelper

    /**
     * #300: final so a subclass cannot run payload work before the
     * gate. Android restores whatever activity was on top when the
     * process died. That activity used to read the PIN-encrypted
     * payloads (Home's "Could not load collections", #300), export
     * the still-empty in-memory list (#289), or crash on a null
     * collection (#291) before EntryActivity's lock ever ran.
     * Subclasses implement [onCreateAdmitted], which is not called
     * until this process has been admitted.
     */
    final override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (shouldBounceUnadmittedSession(accessFactory.isSessionAdmitted)) {
            startActivity(Intent(this, EntryActivity::class.java).apply {
                // #528: CLEAR_TASK is ignored unless NEW_TASK is set too.
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            finish()
            return
        }
        window.statusBarColor = ContextCompat.getColor(this, R.color.v3_primary)
        mHelper = SwipeBackActivityHelper(this)
        mHelper.onActivityCreate();
        overridePendingTransition(R.anim.slide_in, R.anim.no_anim)
        mHelper.swipeBackLayout
            .setScrollThresHold(0.7f)
        onCreateAdmitted(savedInstanceState)
        // #787: a recreated screen under the idle lock must not draw
        // wallet data. The lock window is the only thing on screen.
        if (!shouldDisplayWalletSurface(accessFactory.payloadSession.isPaused)) {
            hideWalletSurface()
        }
    }

    /**
     * Subclass setup. Not called when this process has not passed
     * the PIN / no-PIN gate. Do not call super.onCreate from here.
     */
    protected open fun onCreateAdmitted(savedInstanceState: Bundle?) {}

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        // A bounced activity is finished inside onCreate, before the
        // helper exists. onPostCreate still runs.
        if (!::mHelper.isInitialized) return
         mHelper.onPostCreate()
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(R.anim.no_anim, R.anim.slide_out)
    }

    /**
     * #290: final so a subclass cannot run resume work on a locked
     * session. Subclasses put that work in [onAdmittedResume], which
     * runs only after the session passed the idle check below.
     */
    final override fun onResume() {
        super.onResume()
        resumedActivity = WeakReference(this)
        relocking = false
        // A lock that already dropped the key must not resume wallet work
        // or draw it, even if this instance never saw the timeout itself.
        if (accessFactory.payloadSession.isPaused) {
            hideWalletSurface()
            if (prefsUtil.isPinConfigured()) {
                lockInPlace()
            }
            return
        }
        // Prefs are nullable by design (GenericPrefDelegate<T?>); `!!` here crashed
        // on a fresh install and after clearAll().
        if (prefsUtil.isPinConfigured() && accessFactory.isTimedOut) {
            lockInPlace()
            // Bail out: nothing below may run on a locked session.
            return
        }
        // #511: apply Disable Screenshots both ways. The old branch
        // only ever added FLAG_SECURE, so a flag left by the PIN pad
        // (or a toggle from on to off) stayed for the life of the
        // window. A showing pad keeps the flag until it leaves; its
        // own teardown puts the window back to the setting.
        if (!hasShowingLockScreen()) {
            window.applyScreenshotPolicy(screenshotsBlocked(prefsUtil.displaySecure, prefsUtil.hideAsTasks))
        }
        if (shouldDisplayWalletSurface(accessFactory.payloadSession.isPaused)) {
            showWalletSurface()
        }
        onAdmittedResume()
    }

    /** Resume work for subclasses. Never called while the session is expired. */
    protected open fun onAdmittedResume() {}

    /**
     * The notes dialog is a separate window. Leaving this screen,
     * including a stop or the lock screen covering it, closes that
     * window first so it cannot stay visible over the PIN pad. Closing
     * it here is not a dismissal, so the notes can show again after unlock.
     */
    override fun onPause() {
        if (resumedActivity?.get() === this) {
            resumedActivity = null
        }
        if (!isChangingConfigurations) {
            WhatsNew.dismiss(supportFragmentManager)
        }
        super.onPause()
    }

    /** The idle timer reached a resumed screen. No touch and no extra resume. */
    internal fun lockFromTimer() {
        if (!prefsUtil.isPinConfigured() || !accessFactory.isTimedOut) return
        lockInPlace()
    }

    /** #290: true while a re-lock launched from this activity is on its way up. */
    internal var relocking = false
        private set

    /**
     * #772: true after Yes on the notification rationale, until the system
     * permission result arrives. What's new waits so it does not cover
     * that sheet.
     */
    internal var notificationPermissionRequestOpen = false

    /** #772: unlocked Home may show UI. The lock screen and a re-lock may not. */
    protected fun sessionIsUnlocked(): Boolean {
        if (!accessFactory.isSessionAdmitted) return false
        if (relocking) return false
        if (prefsUtil.isPinConfigured() && accessFactory.isTimedOut) return false
        return true
    }

    /**
     * #290: lock in place. The lock screen is pushed on top of this
     * activity instead of clearing the task, so a correct PIN returns
     * here with the flow intact. The lock screen is opaque and sets the
     * screenshot policy; backing out of it removes the whole task (#528).
     */
    private fun lockInPlace() {
        if (relocking) return
        // Close the notes before the lock activity is started. onPause
        // also closes them, but that runs after the lock window is up.
        WhatsNew.dismiss(supportFragmentManager)
        relocking = true
        // Hide decrypted content before the lock window is up, and before
        // a recreation of this activity can draw it.
        hideWalletSurface()
        IdleSecretWatch.cancelPending()
        // Pause payload work, then wipe the key from this session. A hung
        // write cannot hold that key past the session's bound.
        lockIdleSecrets(accessFactory)
        startActivity(EntryActivity.relockIntent(this))
    }

    /** #787: the activity window is not a place to keep showing wallet data. */
    private fun hideWalletSurface() {
        window.decorView.visibility = View.INVISIBLE
    }

    protected fun showWalletSurface() {
        window.decorView.visibility = View.VISIBLE
    }

    /** #787: false while the idle lock has paused payload access. */
    protected fun walletSurfaceOpen(): Boolean =
        shouldDisplayWalletSurface(accessFactory.payloadSession.isPaused)

    /**
     * #290: the idle clock used to count 15 minutes from the last
     * *unlock*, so an actively-used session hit the wall mid-flow and
     * lost whatever screen it was on. Every user interaction now
     * refreshes the timestamp; the wall still applies in full after
     * real inactivity, and every onResume still enforces it.
     *
     * EntryActivity is a plain AppCompatActivity - not a
     * SentinelActivity - so this can never fire on the lock pad
     * itself. A touch inside the window only moves the idle clock.
     * The lock path above is what pauses payload work and clears the key.
     */
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (prefsUtil.isPinConfigured()) {
            // #290: never revives an expired window. An activity that
            // stayed in front past the window locks on this touch, not
            // at the next resume.
            val refreshed = accessFactory.refreshIfActive()
            if (shouldRelockOnInteraction(refreshed)) {
                lockInPlace()
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
        }
        return super.onOptionsItemSelected(item)
    }

    protected fun askCameraPermission() {
        MaterialAlertDialogBuilder(this)
            .setTitle(resources.getString(R.string.permission_alert_dialog_title_camera))
            .setMessage(resources.getString(R.string.permission_dialog_message_camera))
            .setNegativeButton(resources.getString(R.string.no)) { _, _ ->
                onCameraRationaleDeclined()
            }
            .setPositiveButton(resources.getString(R.string.yes)) { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    requestPermissions(arrayOf(Manifest.permission.CAMERA),
                        CAMERA_PERMISSION
                    )
                }
            }
            .show()
    }

    /**
     * #299: the rationale's NO used to show AddNewPubKeyBottomSheet
     * unconditionally, so a first-run user who declined the camera on
     * the way to Dojo setup was dumped on the xpub scanner and never
     * offered the Dojo sheet - even though pairing via Paste needs no
     * camera. The default below is the old behaviour verbatim, kept
     * for callers whose ask really is a pubkey add
     * (CollectionEditActivity's FAB); HomeActivity overrides it to
     * route through the same connectingDojo branch its
     * onRequestPermissionsResult already runs.
     */
    protected open fun onCameraRationaleDeclined() {
        val bottomSheetFragment = AddNewPubKeyBottomSheet()
        bottomSheetFragment.show(supportFragmentManager, bottomSheetFragment.tag)
    }

    /**
     * [onComplete] fires once this dialog is dismissed (any button, or tapped
     * outside) so callers that also need to show their own popup - e.g. the
     * initial-setup flow queuing the dojo setup sheet next - can wait for it
     * instead of showing both at once.
     */
    protected fun askNotificationPermission(onComplete: () -> Unit = {}) {
        notificationPermissionRequestOpen = false
        MaterialAlertDialogBuilder(this)
            .setTitle(resources.getString(R.string.permission_alert_dialog_title_notifications))
            .setMessage(resources.getString(R.string.permission_dialog_message_notifications))
            .setNegativeButton(resources.getString(R.string.no)) { _, _ ->
                Toast.makeText(this, "Notification permissions denied.", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton(resources.getString(R.string.yes)) { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionRequestOpen = true
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                        NOTIF_PERMISSION
                    )
                }
            }
            .setOnDismissListener { onComplete() }
            .show()
    }

    //Gets NavBar Height
    public fun getNavHeight(): Float {
        val resourceId: Int = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (resourceId > 0) {
            resources.getDimension(resourceId)
        } else 0F
    }

    //Gets StatusBar Height
    public fun getStatusBarHeight(): Int {
        var result = 0
        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        if (resourceId > 0) {
            result = resources.getDimensionPixelSize(resourceId)
        }
        return result
    }

    override fun getSwipeBackLayout(): SwipeBackLayout? {
        return mHelper.swipeBackLayout
    }

    override fun setSwipeBackEnable(enable: Boolean) {
        swipeBackLayout!!.setEnableGesture(enable)
    }

    override fun scrollToFinishActivity() {
        swipeBackLayout!!.scrollToFinishActivity()
    }

    companion object {
        const val CAMERA_PERMISSION = 20
        const val NOTIF_PERMISSION = 33

        @Volatile
        private var resumedActivity: WeakReference<SentinelActivity>? = null

        internal fun lockResumedFromTimer() {
            resumedActivity?.get()?.lockFromTimer()
        }
    }

}