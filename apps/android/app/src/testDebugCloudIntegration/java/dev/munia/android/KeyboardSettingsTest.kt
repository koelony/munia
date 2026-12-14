package dev.munia.android

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.Switch
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeyboardSettingsTest {
    private fun settings() = Robolectric.buildActivity(MainActivity::class.java)
        .create(Bundle().apply { putString("screen", "SETTINGS") }).start().resume().visible()

    private fun toggle(activity: MainActivity) =
        activity.window.decorView.findViewByDescription("Munia Keyboard") as Switch

    private fun View.findViewByDescription(description: String): View? {
        if (contentDescription == description) return this
        if (this is ViewGroup) for (i in 0 until childCount) {
            getChildAt(i).findViewByDescription(description)?.let { return it }
        }
        return null
    }

    private fun setListed(context: Context, enabled: Boolean) {
        val method = InputMethodInfo(context.packageName, MuniaKeyboard::class.java.name, "Munia", null)
        shadowOf(context.getSystemService(InputMethodManager::class.java))
            .setEnabledInputMethodInfoList(if (enabled) listOf(method) else emptyList())
        context.contentResolver.notifyChange(Settings.Secure.getUriFor(Settings.Secure.ENABLED_INPUT_METHODS), null)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun turningOnOpensSystemSettingsAfterConfirmationAndTracksSystemChanges() {
        val controller = settings()
        val activity = controller.get()
        val toggle = toggle(activity)
        toggle.performClick()
        assertFalse(toggle.isChecked)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(dialog.isShowing)
        assertNull(shadowOf(activity).nextStartedActivity)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Settings.ACTION_INPUT_METHOD_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        setListed(activity, true)
        assertTrue(toggle.isChecked)
        setListed(activity, false)
        assertFalse(toggle.isChecked)
        controller.pause().stop().destroy()
    }

    @Test fun offDisablesComponentAndOnRestoresRememberedSystemChoice() {
        val controller = settings()
        val activity = controller.get()
        val component = ComponentName(activity, MuniaKeyboard::class.java)
        val toggle = toggle(activity)
        setListed(activity, true)
        toggle.performClick()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            activity.packageManager.getComponentEnabledSetting(component))
        assertFalse(toggle.isChecked)
        assertNull(shadowOf(activity).nextStartedActivity)
        setListed(activity, false)
        toggle.performClick()
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            activity.packageManager.getComponentEnabledSetting(component))
        setListed(activity, true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
        assertTrue(toggle.isChecked)
        assertTrue(toggle.isEnabled)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        controller.pause().stop().destroy()
    }

    @Test fun guideRestoresDisabledComponentBeforeOpeningSystemSettings() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        val component = ComponentName(activity, MuniaKeyboard::class.java)
        activity.packageManager.setComponentEnabledSetting(component,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        controller.create(Bundle().apply { putString("screen", "KEYBOARD_GUIDE") }).start().resume().visible()
        val matches = ArrayList<View>()
        activity.window.decorView.findViewsWithText(matches, "Enable Munia", View.FIND_VIEWS_WITH_TEXT)
        matches.filterIsInstance<Button>().first { it.text == "Enable Munia" }.performClick()
        assertEquals(Settings.ACTION_INPUT_METHOD_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
            activity.packageManager.getComponentEnabledSetting(component))
        controller.pause().stop().destroy()
    }

    @Test fun keyboardLinkOpensSettingsInANewTask() {
        val keyboard = Robolectric.buildService(MuniaKeyboard::class.java).create()
        val service = keyboard.get()
        val frame = service.onCreateInputView()
        service.onStartInputView(EditorInfo(), false)
        val link = checkNotNull(frame.findViewByDescription("Open Munia settings"))
        assertTrue(link.minimumHeight >= service.dp(48) && link.minimumWidth >= service.dp(48))
        link.performClick()
        val intent = shadowOf(service).nextStartedActivity
        assertEquals(ComponentName(service, MainActivity::class.java), intent.component)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        val activity = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        assertFalse(toggle(activity.get()).isChecked)
        activity.pause().stop().destroy()
        keyboard.destroy()
    }
}
