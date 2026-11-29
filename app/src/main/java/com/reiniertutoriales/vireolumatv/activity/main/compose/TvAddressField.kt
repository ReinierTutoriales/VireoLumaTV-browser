package com.reiniertutoriales.vireolumatv.activity.main.compose

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Text
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import com.reiniertutoriales.vireolumatv.Config
import com.reiniertutoriales.vireolumatv.R
import com.reiniertutoriales.vireolumatv.webengine.webview.HomePage
import com.reiniertutoriales.vireolumatv.webengine.webview.safeHomeAssetPath

/**
 * Two explicit modes prevent D-pad focus from opening the IME: a real editable text field is only
 * mounted after the user activates the address. [cancelRequest] (count, restore focus) ends editing;
 * Back restores focus to the address, closing the capsule does not. A new [editorFocusRequest]
 * returns focus to the text being edited. No keyboard or focus side effects occur during composition.
 */
@Composable
fun TvAddressField(
    address: String,
    onSubmit: (String) -> Unit,
    modifier: Modifier = Modifier,
    onCancel: () -> Unit = {},
    onDraftChanged: (String) -> Unit = {},
    onEditingChanged: (Boolean) -> Unit = {},
    onFocusSuggestions: () -> Boolean = { false },
    cancelRequest: Pair<Int, Boolean> = 0 to false,
    submitRequest: Pair<Int, String> = 0 to "",
    editorFocusRequest: Int = 0,
    warning: Boolean = false,
) {
    var editing by remember { mutableStateOf(false) }
    val draft = remember { TextFieldState() }
    val currentOnDraftChanged by rememberUpdatedState(onDraftChanged)
    val editorFocus = remember { FocusRequester() }
    var refocusAddress by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val metrics = LocalChromeMetrics.current
    val shape = RoundedCornerShape(10.dp)
    val hint = stringResource(R.string.address_hint)
    val builtInHome = safeHomeAssetPath(address) == HomePage.FILE || address == Config.HOME_URL_ALIAS
    val certificateWarning = stringResource(R.string.cert_invalid)
    fun cancelEditing(restoreFocus: Boolean) {
        editing = false
        onEditingChanged(false)
        keyboard?.hide()
        focusManager.clearFocus()
        refocusAddress = restoreFocus
        onCancel()
    }
    fun submitEditing() {
        val target = draft.text.toString().trim()
        if (target.isNotEmpty()) {
            editing = false
            onEditingChanged(false)
            keyboard?.hide()
            focusManager.clearFocus()
            onSubmit(target)
        }
    }

    LaunchedEffect(cancelRequest) {
        if (cancelRequest.first > 0 && editing) cancelEditing(cancelRequest.second)
    }
    LaunchedEffect(editorFocusRequest) {
        if (editorFocusRequest > 0 && editing) editorFocus.requestFocus()
    }
    LaunchedEffect(submitRequest) {
        if (submitRequest.first > 0 && editing) {
            draft.setTextAndPlaceCursorAtEnd(submitRequest.second)
            submitEditing()
        }
    }

    // If the host removes this field while the IME is active, release it explicitly.
    DisposableEffect(editing) {
        onDispose { if (editing) keyboard?.hide() }
    }

    if (editing) {
        LaunchedEffect(Unit) {
            editorFocus.requestFocus()
            keyboard?.show()
        }
        LaunchedEffect(draft) {
            snapshotFlow { draft.text.toString() }.collect { text ->
                currentOnDraftChanged(text)
            }
        }
        BasicTextField(
            state = draft,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = TextStyle(color = Color.White, fontSize = metrics.body),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(Color.White),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri),
            onKeyboardAction = { submitEditing() },
            modifier = modifier
                .testTag("home_search")
                .focusRequester(editorFocus)
                .fillMaxWidth()
                .background(Color.Black, shape)
                .border(2.dp, Color.White, shape)
                .onPreviewKeyEvent { event ->
                    when {
                        event.type == KeyEventType.KeyUp &&
                            (event.key == Key.Escape || event.key == Key.Back) -> {
                            cancelEditing(restoreFocus = true)
                            true
                        }
                        event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown ->
                            onFocusSuggestions()
                        else -> false
                    }
                }
                .heightIn(min = metrics.control),
            decorator = { field ->
                Box(Modifier.padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) { field() }
            },
        )
    } else {
        val addressFocus = remember { FocusRequester() }
        LaunchedEffect(refocusAddress) {
            if (refocusAddress) {
                if (addressFocus.requestFocus()) refocusAddress = false
            }
        }
        val interaction = remember { MutableInteractionSource() }
        val focused by interaction.collectIsFocusedAsState()
        val hovered by interaction.collectIsHoveredAsState()
        val surface by animateColorAsState(
            targetValue = TvControlColors.surface(focused, hovered),
            label = "tv-address-surface",
        )
        Box(
            modifier = modifier
                .testTag("home_search")
                .focusRequester(addressFocus)
                .fillMaxWidth()
                .background(surface, shape)
                .border(if (focused) 2.dp else 1.dp, TvControlColors.border(focused, hovered), shape)
                .semantics {
                    contentDescription = hint
                    if (warning) stateDescription = certificateWarning
                }
                .clickable(interactionSource = interaction, indication = null) {
                    draft.setTextAndPlaceCursorAtEnd(if (builtInHome) "" else address)
                    editing = true
                    onEditingChanged(true)
                }
                .heightIn(min = metrics.control)
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = if (builtInHome) stringResource(R.string.home_title) else address.ifBlank { hint },
                color = when {
                    address.isBlank() -> Color.Gray
                    // The page is the certificate warning for this address.
                    warning -> CertificateWarningColor
                    else -> Color.White
                },
                fontSize = metrics.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private val CertificateWarningColor = Color(0xFFF87171)
