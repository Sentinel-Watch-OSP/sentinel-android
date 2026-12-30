package com.samourai.sentinel.disguise

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.samourai.sentinel.ui.utils.PREFS_OMITTED_FROM_BACKUP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The controller against Robolectric's package manager and the merged manifest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DisguisePackageManagerTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val pm: PackageManager = app.packageManager
    private val main = ComponentName(app.packageName, DisguiseController.MAIN_ENTRY)
    private val stealth = ComponentName(app.packageName, DisguiseController.STEALTH_ENTRY)

    @Test
    fun `hide and show round trip through the package manager`() {
        val controller = DisguiseController.forApp(app)
        assertFalse(controller.isHidden())
        assertEquals(DisguiseController.Result.UNCHANGED, controller.repair(storedHidden = false))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, pm.getComponentEnabledSetting(main))

        assertEquals(DisguiseController.Result.SWITCHED, controller.setHidden(true))
        assertTrue(controller.isHidden())
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(stealth))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(main))

        assertEquals(DisguiseController.Result.SWITCHED, controller.setHidden(false))
        assertFalse(controller.isHidden())
        assertTrue(controller.isMainEnabled())
        assertFalse(controller.isStealthEnabled())
    }

    @Test
    fun `the Hide as Tasks setting never rides a backup`() {
        assertTrue("hideAsTasks" in PREFS_OMITTED_FROM_BACKUP)
    }
}
