package com.reiniertutoriales.vireolumatv.activity.main

import android.os.Looper
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import com.reiniertutoriales.vireolumatv.R
import com.reiniertutoriales.vireolumatv.VireoLumaTVApp
import com.reiniertutoriales.vireolumatv.activity.main.compose.VireoTvTheme
import com.reiniertutoriales.vireolumatv.activity.main.compose.TvControlColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = VireoLumaTVApp::class, sdk = [28])
class AppMenuPanelTest {
    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun tag(entry: AppMenuEntry) = "menu_${entry.name.lowercase()}"

    private fun showMenu(onPick: (AppMenuEntry) -> Unit = {}) {
        compose.setContent { VireoTvTheme { TvAppMenu(appMenuEntries(), onPick) } }
        compose.waitForIdle()
    }

    @Test fun everyEntryIsShownInOrderAndTheFirstHasFocus() {
        showMenu()
        appMenuEntries().forEach { entry ->
            compose.onNodeWithTag(tag(entry)).assertExists()
            compose.onNodeWithText(context.getString(entry.label)).assertExists()
        }
        compose.onNodeWithTag(tag(appMenuEntries().first())).assertIsFocused()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun dpadDownMovesToTheNextEntry() {
        showMenu()
        val entries = appMenuEntries()
        compose.onNodeWithTag(tag(entries[0])).performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithTag(tag(entries[1])).assertIsFocused()
    }

    @Test fun choosingAnEntryRunsItOnce() {
        val picked = mutableListOf<AppMenuEntry>()
        showMenu { picked += it }
        compose.onNodeWithTag(tag(AppMenuEntry.SETTINGS)).performClick()
        assertEquals(listOf(AppMenuEntry.SETTINGS), picked)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun everyEntryIsReachableDownAndBackUpWithoutActivation() {
        val picked = mutableListOf<AppMenuEntry>()
        showMenu { picked += it }
        val entries = appMenuEntries()
        entries.zipWithNext().forEach { (current, next) ->
            compose.onNodeWithTag(tag(current)).performKeyInput { pressKey(Key.DirectionDown) }
            compose.onNodeWithTag(tag(next)).assertIsFocused()
        }
        entries.reversed().zipWithNext().forEach { (current, next) ->
            compose.onNodeWithTag(tag(current)).performKeyInput { pressKey(Key.DirectionUp) }
            compose.onNodeWithTag(tag(next)).assertIsFocused()
        }
        assertTrue(picked.isEmpty())
        compose.onNodeWithTag(tag(entries.first())).performKeyInput { pressKey(Key.DirectionCenter) }
        assertEquals(listOf(entries.first()), picked)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun mouseHoverDoesNotActivateAndClickDoesNotRequireDpadFocus() {
        val picked = mutableListOf<AppMenuEntry>()
        showMenu { picked += it }
        val target = compose.onNodeWithTag(tag(AppMenuEntry.SETTINGS)).performScrollTo()
        target.performMouseInput { enter(center) }
        assertTrue(picked.isEmpty())
        target.performMouseInput { click(); exit() }
        assertEquals(listOf(AppMenuEntry.SETTINGS), picked)
        compose.onNodeWithTag(tag(AppMenuEntry.HISTORY)).performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithTag(tag(AppMenuEntry.FAVORITES)).assertIsFocused()
        assertEquals(listOf(AppMenuEntry.SETTINGS), picked)
    }

    @Test fun touchOnAnUnfocusedEntryRunsItOnce() {
        val picked = mutableListOf<AppMenuEntry>()
        showMenu { picked += it }
        compose.onNodeWithTag(tag(AppMenuEntry.DOWNLOADS)).performScrollTo().performTouchInput { click() }
        assertEquals(listOf(AppMenuEntry.DOWNLOADS), picked)
    }

    @OptIn(ExperimentalTestApi::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun holdingOkShowsPressUntilReleaseWithoutMovingFocus() {
        val picked = mutableListOf<AppMenuEntry>()
        showMenu { picked += it }
        val first = appMenuEntries().first()
        val target = compose.onNodeWithTag(tag(first)).assertIsFocused()
        fun surface() = target.captureToImage().let { image -> image.toPixelMap()[image.width / 2, 8] }
        target.performKeyInput { keyDown(Key.DirectionCenter) }
        assertEquals(TvControlColors.Pressed, surface())
        assertTrue(picked.isEmpty())
        target.performKeyInput { keyUp(Key.DirectionCenter) }
        target.assertIsFocused()
        assertEquals(TvControlColors.Focused, surface())
        assertEquals(listOf(first), picked)
    }

    @OptIn(ExperimentalTestApi::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun hoverChangesTheSurfaceAndExitRestoresIt() {
        showMenu()
        val target = compose.onNodeWithTag(tag(AppMenuEntry.SETTINGS)).performScrollTo()
        fun surface() = target.captureToImage().let { image -> image.toPixelMap()[image.width / 2, 8] }
        assertEquals(TvControlColors.Idle, surface())
        target.performMouseInput { enter(center) }
        assertEquals(TvControlColors.Hovered, surface())
        target.performMouseInput { exit() }
        assertEquals(TvControlColors.Idle, surface())
    }

    private fun openPanel(onPick: (AppMenuEntry) -> Unit): AppMenuPanel {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).apply {
            get().setTheme(R.style.AppTheme)
            setup()
        }
        return AppMenuPanel(host.get(), appMenuEntries(), onPick).apply {
            show()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun pickingClosesThePanelAndRunsTheEntryOnce() {
        val picked = mutableListOf<AppMenuEntry>()
        val panel = openPanel { picked += it }
        panel.pick(AppMenuEntry.SETTINGS)
        panel.pick(AppMenuEntry.HISTORY)
        assertEquals(listOf(AppMenuEntry.SETTINGS), picked)
        assertFalse(panel.isShowing)
    }

    @Test fun backClosesThePanelWithoutChoosing() {
        val picked = mutableListOf<AppMenuEntry>()
        val panel = openPanel { picked += it }
        panel.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        panel.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(panel.isShowing)
        assertTrue(picked.isEmpty())
    }
}
