package com.reiniertutoriales.vireobrowsertv.activity.main.dialogs.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentDialog
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.reiniertutoriales.vireobrowsertv.R
import com.reiniertutoriales.vireobrowsertv.activity.main.AdBlocker
import com.reiniertutoriales.vireobrowsertv.activity.main.BrowserSettings
import com.reiniertutoriales.vireobrowsertv.activity.main.MainActivity
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.LocalChromeMetrics
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.TvControlColors
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.TvFocusScale
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.TvListRow
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.TvSymbol
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.TvSymbolIcon
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.VireoTvTheme
import com.reiniertutoriales.vireobrowsertv.activity.main.compose.tvFocusScale
import com.reiniertutoriales.vireobrowsertv.utils.activemodel.ScreenModels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** The settings pages, in tab order. */
internal enum class SettingsTab(@StringRes val label: Int, val tag: String, val icon: TvSymbol) {
    GENERAL(R.string.settings_tab_general, "general_page_tab", TvSymbol.Settings),
    SHORTCUTS(R.string.settings_tab_shortcuts, "shortcuts_page_tab", TvSymbol.Dpad),
    ABOUT(R.string.settings_tab_about, "about_page_tab", TvSymbol.Globe),
}

/**
 * Full-screen settings with General, Shortcuts and About pages. Only activating a tab switches the
 * page, never focus alone; the pages' state lives here while the screen is open, so unsaved text
 * survives a page switch. The General text values apply on close, and focus returns where it was.
 */
class SettingsScreen internal constructor(
    context: Context,
    model: BrowserSettings,
    onBlockerChanged: () -> Unit,
    onBlockerReloadRequested: () -> Unit,
) : ComponentDialog(context, R.style.SettingsScreen) {
    constructor(context: Context, model: BrowserSettings) : this(
        context, model,
        { (context.activity() as? MainActivity)?.refreshAdblockSettings() },
        { (context.activity() as? MainActivity)?.requestAdblockDocumentReload() },
    )

    private val blockerAtOpen = model.config.adBlockEnabled
    private val youtubeRulesAtOpen = model.config.youtubeListRules
    private val activity = context.activity()
    private val scope = CoroutineScope(SupervisorJob(
        (activity as LifecycleOwner).lifecycleScope.coroutineContext[Job]) + Dispatchers.Main.immediate)
    internal val general = GeneralPage(context, model, ScreenModels.get(AdBlocker::class, activity), scope,
        onBlockerChanged = onBlockerChanged)
    internal val about = AboutPage(context, scope, onDone = ::dismiss)
    private var previousFocus: View? = null

    init {
        setContentView(ComposeView(context).apply {
            setContent { VireoTvTheme { SettingsContent(general, about) } }
        })
        setOnDismissListener {
            general.save()
            if (model.config.adBlockEnabled != blockerAtOpen ||
                model.config.youtubeListRules != youtubeRulesAtOpen) onBlockerReloadRequested()
        }
    }

    override fun show() {
        previousFocus = activity.window?.decorView?.findFocus()
        super.show()
    }

    override fun dismiss() {
        scope.cancel()
        about.close()
        super.dismiss()
        previousFocus?.takeIf { it.isAttachedToWindow && it.isFocusable && it.isShown }?.requestFocus()
        previousFocus = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
}

internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

internal fun Context.activity(): Activity = findActivity() ?: error("Activity context required")

/** Tabs on top and one active page below, inside the overscan-safe area. */
@Composable
internal fun SettingsContent(general: GeneralPage, about: AboutPage) {
    var page by remember { mutableStateOf(SettingsTab.GENERAL) }
    val context = LocalContext.current
    val metrics = LocalChromeMetrics.current
    val requesters = remember { SettingsTab.entries.associateWith { FocusRequester() } }
    Column(
        // The window draws the black backdrop (SettingsScreen style); no second full-screen fill.
        Modifier.semantics { testTagsAsResourceId = true }.fillMaxSize()
            .padding(start = metrics.edge, end = metrics.edge, top = metrics.top),
    ) {
        // One focus group: Up from the page returns to the tab focused last, else the shown one.
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .focusRestorer(requesters.getValue(page)).focusGroup().padding(vertical = metrics.gap / 2),
            horizontalArrangement = Arrangement.spacedBy(metrics.gap)) {
            SettingsTab.entries.forEach { tab ->
                SettingsTabChip(tab, tab == page, Modifier.focusRequester(requesters.getValue(tab))) { page = tab }
            }
        }
        // An outgoing page must not compete with the selected page for D-pad focus.
        key(page) {
            val window = LocalWindowInfo.current.containerDpSize
            val indexed = page == SettingsTab.GENERAL && window.width >= metrics.row * 18 &&
                window.height >= metrics.row * 10 && LocalDensity.current.fontScale <= 1.2f
            val index = if (indexed) remember { SectionIndex(requesters.getValue(SettingsTab.GENERAL)) } else null
            // The margin is outside the scroll, so the focused row never reaches the edge TVs may crop.
            Row(Modifier.fillMaxWidth().weight(1f).padding(top = metrics.gap * 2, bottom = metrics.top),
                horizontalArrangement = Arrangement.spacedBy(metrics.gap * 3)) {
                if (index != null) SectionMenu(index)
                Column(Modifier.weight(1f).focusGroup().verticalScroll(rememberScrollState())) {
                    when (page) {
                        SettingsTab.GENERAL -> general.Content(index)
                        SettingsTab.SHORTCUTS -> ShortcutsPage(context)
                        SettingsTab.ABOUT -> about.Content()
                    }
                }
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { requesters.getValue(SettingsTab.GENERAL).requestFocus() } }
}

@Composable
private fun SettingsTabChip(tab: SettingsTab, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val metrics = LocalChromeMetrics.current
    val shape = RoundedCornerShape(metrics.row / 2)
    val colors = MaterialTheme.colorScheme
    val foreground = when {
        focused && !pressed -> colors.onPrimary
        selected && !pressed -> colors.onPrimaryContainer
        else -> colors.onSurface
    }
    Row(
        modifier.testTag(tab.tag).semantics { this.selected = selected }
            .defaultMinSize(minWidth = metrics.row * 2, minHeight = metrics.row)
            .clickable(interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick)
            .tvFocusScale(focused, pressed, TvFocusScale.CHIP)
            .background(when {
                pressed -> TvControlColors.Pressed
                focused -> colors.primary
                selected -> colors.primaryContainer
                else -> TvControlColors.surface(false, hovered)
            }, shape)
            .then(if (focused || hovered) Modifier.border(2.dp,
                TvControlColors.border(focused, hovered), shape) else Modifier)
            .padding(horizontal = metrics.gap * 2, vertical = metrics.gap),
        horizontalArrangement = Arrangement.spacedBy(metrics.gap, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvSymbolIcon(tab.icon, Modifier.size(metrics.icon), tint = foreground)
        Text(stringResource(tab.label), fontSize = metrics.body, color = foreground)
    }
}

internal enum class GeneralSection(@StringRes val title: Int, val icon: TvSymbol) {
    Browsing(R.string.settings_section_browsing, TvSymbol.Globe),
    Protection(R.string.settings_section_protection, TvSymbol.Block),
    Display(R.string.settings_section_display, TvSymbol.Video),
    Remote(R.string.settings_section_remote, TvSymbol.Dpad),
    Advanced(R.string.settings_section_advanced, TvSymbol.Settings),
}

internal class SectionIndex(val tab: FocusRequester) {
    val links = GeneralSection.entries.associateWith { FocusRequester() }
    val targets = GeneralSection.entries.associateWith { FocusRequester() }
    var current by mutableStateOf(GeneralSection.Browsing)
}

@Composable
private fun SectionMenu(index: SectionIndex) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val metrics = LocalChromeMetrics.current
    Column(Modifier.width(metrics.row * 5).focusGroup().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(metrics.gap)) {
        GeneralSection.entries.forEach { section ->
            val target = index.targets.getValue(section)
            TvListRow(
                title = stringResource(section.title),
                symbol = section.icon,
                selected = index.current == section,
                modifier = Modifier.testTag("section_${section.name}")
                    .focusRequester(index.links.getValue(section))
                    .focusProperties {
                        if (rtl) left = target else right = target
                        if (section == GeneralSection.Browsing) up = index.tab
                        if (section == GeneralSection.Advanced) down = FocusRequester.Cancel
                    }
                    .semantics { selected = index.current == section },
                onClick = { target.requestFocus() },
            )
        }
    }
}
