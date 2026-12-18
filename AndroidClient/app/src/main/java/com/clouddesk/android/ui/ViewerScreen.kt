package com.clouddesk.android.ui

import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.clouddesk.android.core.InputMode
import com.clouddesk.android.core.KeyMap
import com.clouddesk.android.core.LatchState
import com.clouddesk.android.core.Modifier as KeyModifier
import com.clouddesk.android.core.MouseButton
import com.clouddesk.android.input.PointerSink
import com.clouddesk.android.input.TouchEngine
import com.clouddesk.android.input.TouchPoint
import com.clouddesk.android.input.Viewport
import kotlinx.coroutines.delay
import org.webrtc.SurfaceViewRenderer

/**
 * Remote viewer: SurfaceViewRenderer + TouchEngine gestures + special-keys bar +
 * soft-keyboard text + separate resolution/FPS/bitrate quality sheet.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun ViewerScreen(vm: AppViewModel, state: UiState) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val renderer = remember { SurfaceViewRenderer(context) }
    val viewport = remember { Viewport() }
    var viewportTick by remember { mutableStateOf(0) }
    val engine = remember(vm) {
        TouchEngine(
            sink = object : PointerSink {
                override fun moveAbsolute(nx: Double, ny: Double) = vm.pointerMoveAbsolute(nx, ny)
                override fun moveRelative(dx: Int, dy: Int) = vm.pointerMoveRelative(dx, dy)
                override fun button(button: MouseButton, down: Boolean) = vm.pointerButton(button, down)
                override fun wheel(dx: Int, dy: Int) = vm.pointerWheel(dx, dy)
            },
            viewport = viewport,
            mode = { vm.state.value.inputMode },
            inputAllowed = { vm.state.value.permissions.input },
            onViewportChanged = { viewportTick++ },
        )
    }

    var showKeyboard by remember { mutableStateOf(false) }
    var showQuality by remember { mutableStateOf(false) }
    var showStats by remember { mutableStateOf(false) }
    var keyboardText by remember { mutableStateOf("") }

    DisposableEffect(renderer) {
        vm.viewerPeer.attachRenderer(renderer)
        onDispose {
            engine.cancel()
            vm.viewerPeer.detachRenderer()
        }
    }
    LaunchedEffect(state.videoWidth, state.videoHeight) {
        if (state.videoWidth > 0 && state.videoHeight > 0) {
            viewport.setVideo(state.videoWidth, state.videoHeight)
        }
    }
    // Long-press detection for TouchEngine.
    LaunchedEffect(Unit) {
        while (true) {
            delay(40)
            engine.onTick(android.os.SystemClock.uptimeMillis())
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(CdColors.Background)) {
        // Top bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(state.connectedHostName.ifBlank { "Computer" }, style = MaterialTheme.typography.titleMedium)
                Text(
                    buildString {
                        append(state.connectionState.ifBlank { "connecting" })
                        state.transport?.let { append(" · $it") }
                        if (!state.permissions.input) append(" · view only")
                        if (state.clipboardSharing && state.permissions.clipboard) append(" · clipboard on")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = CdColors.TextMuted,
                )
            }
            TextButton(onClick = { showStats = !showStats }) { Text("Stats") }
            TextButton(onClick = { showQuality = true }) { Text("Quality") }
            TextButton(onClick = { vm.go(Screen.FILES) }) { Text("Files") }
            Button(
                onClick = { vm.disconnect() },
                shape = RoundedCornerShape(CdRadius.Control),
            ) { Text("Disconnect") }
        }

        if (state.monitors.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                state.monitors.forEach { monitor ->
                    FilterChip(
                        selected = state.activeMonitor == monitor.id,
                        onClick = { vm.switchMonitor(monitor.id) },
                        label = {
                            Text(
                                monitor.name + if (monitor.primary) " (main)" else "" +
                                    if (monitor.w > 0) " ${monitor.w}×${monitor.h}" else "",
                            )
                        },
                    )
                }
            }
        }

        // Video + touch overlay
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(CdColors.Background)
                .onSizeChanged { size -> viewport.setView(size.width.toFloat(), size.height.toFloat()) },
        ) {
            val tick = viewportTick // read in composition so pinch-zoom recomposes the renderer
            AndroidView(
                factory = { renderer },
                update = { view ->
                    // Apply pinch-zoom/pan exactly as Viewport defines it.
                    @Suppress("UNUSED_EXPRESSION") tick
                    view.scaleX = viewport.scale
                    view.scaleY = viewport.scale
                    view.translationX = viewport.tx
                    view.translationY = viewport.ty
                },
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInteropFilter { event ->
                        val points = when (event.actionMasked) {
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> emptyList()
                            else -> (0 until event.pointerCount).map { i ->
                                TouchPoint(
                                    id = event.getPointerId(i).toLong(),
                                    x = event.getX(i),
                                    y = event.getY(i),
                                )
                            }
                        }
                        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            engine.cancel()
                        } else {
                            engine.onTouch(event.eventTime, points)
                        }
                        true
                    },
            )
            if (state.videoWidth == 0) {
                Text(
                    "Waiting for video…\nThe person at the computer must approve first.",
                    color = CdColors.TextMuted,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                )
            }
            if (showStats) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = CdColors.Card.copy(alpha = 0.92f)),
                    shape = RoundedCornerShape(CdRadius.Control),
                    modifier = Modifier.align(Alignment.TopStart).padding(10.dp),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        val m = state.measured
                        Text("Measured on this phone", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "FPS: ${m.fps?.let { "%.0f".format(it) } ?: "—"}" +
                                "   Bitrate: ${m.kbps?.let { "%.1f Mbit/s".format(it / 1000.0) } ?: "—"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Resolution: ${if (m.width != null) "${m.width}×${m.height}" else "—"}" +
                                "   RTT: ${m.rttMs?.let { "%.0f ms".format(it) } ?: "—"}" +
                                "   Loss: ${m.lossPercent?.let { "%.1f%%".format(it) } ?: "—"}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        state.hostStats?.let { hs ->
                            Text(
                                "Host reports: encode ${hs.fpsEnc?.let { "%.0f fps".format(it) } ?: "—"}" +
                                    ", ${hs.kbps?.let { "%.1f Mbit/s".format(it / 1000.0) } ?: "—"}" +
                                    ", dropped ${hs.dropped ?: "—"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = CdColors.TextMuted,
                            )
                        }
                        Text(
                            "Transport: ${state.transport ?: "—"} (lan = same network, relay = via TURN)",
                            style = MaterialTheme.typography.bodySmall,
                            color = CdColors.TextMuted,
                        )
                    }
                }
            }
        }

        // Bottom controls
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = state.inputMode == InputMode.DIRECT,
                onClick = { vm.setInputMode(InputMode.DIRECT) },
                label = { Text("Direct") },
            )
            FilterChip(
                selected = state.inputMode == InputMode.TRACKPAD,
                onClick = { vm.setInputMode(InputMode.TRACKPAD) },
                label = { Text("Trackpad") },
            )
            Spacer(Modifier.width(4.dp))
            OutlinedButton(
                onClick = { showKeyboard = !showKeyboard },
                shape = RoundedCornerShape(CdRadius.Control),
            ) { Text(if (showKeyboard) "Hide keys" else "Keyboard") }
            OutlinedButton(
                onClick = {
                    val text = clipboard.getText()?.text
                    if (text.isNullOrEmpty()) {
                        vm.sendClipboard("")
                    } else {
                        vm.sendClipboard(text)
                    }
                },
                enabled = state.permissions.clipboard,
                shape = RoundedCornerShape(CdRadius.Control),
            ) { Text("Send clipboard") }
        }

        if (showKeyboard) {
            // Sticky modifiers + special keys
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                @Suppress("UNUSED_EXPRESSION") state.latchVersion
                KeyModifier.entries.forEach { modifier ->
                    val latch = vm.modifierLatch.state(modifier)
                    FilterChip(
                        selected = latch != LatchState.OFF,
                        onClick = { vm.tapModifier(modifier) },
                        label = {
                            Text(
                                modifier.label + when (latch) {
                                    LatchState.ONCE -> " •"
                                    LatchState.LOCKED -> " 🔒"
                                    LatchState.OFF -> ""
                                },
                            )
                        },
                    )
                }
                KeyMap.SPECIAL_BAR_CODES.forEach { code ->
                    FilterChip(
                        selected = false,
                        onClick = { vm.sendSpecialKey(code) },
                        label = { Text(specialKeyLabel(code)) },
                    )
                }
            }
            OutlinedTextField(
                value = keyboardText,
                onValueChange = { newValue ->
                    val old = keyboardText
                    when {
                        newValue.length > old.length -> {
                            // Send only the added suffix (handles IME commits/autocorrect append).
                            if (newValue.startsWith(old)) {
                                vm.sendTextInput(newValue.substring(old.length))
                            } else {
                                vm.sendTextInput(newValue)
                            }
                        }
                        newValue.length < old.length -> vm.sendBackspace(old.length - newValue.length)
                    }
                    keyboardText = if (newValue.length > 512) "" else newValue
                },
                label = { Text("Type on the computer") },
                placeholder = { Text("Tap here and type…") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        vm.sendSpecialKey("Enter")
                        keyboardText = ""
                    },
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            )
            Text(
                "Tap Ctrl/Alt/Win once to apply to the next key or click, twice to lock. " +
                    "With a modifier latched, typed letters become real key chords (Ctrl+C).",
                style = MaterialTheme.typography.bodySmall,
                color = CdColors.TextMuted,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
            Spacer(Modifier.height(6.dp))
        }
    }

    if (showQuality) {
        ModalBottomSheet(
            onDismissRequest = { showQuality = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = CdColors.Surface,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
            ) {
                Text("Stream quality", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Resolution, frame rate and bitrate are chosen separately and sent as a custom " +
                        "request. The computer clamps to what it can encode (max 120 fps) and the " +
                        "Stats overlay shows measured values, not promises.",
                    style = MaterialTheme.typography.bodySmall,
                    color = CdColors.TextMuted,
                )
                Spacer(Modifier.height(12.dp))
                QualityPickersUi(
                    resolution = state.resolution,
                    fps = state.fps,
                    bitrate = state.bitrate,
                    adaptive = state.adaptive,
                    onChange = { res, fps, bitrate, adaptive ->
                        vm.applyQualityPickers(res, fps, bitrate, adaptive)
                    },
                    onPreset = { vm.applyPreset(it) },
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { showQuality = false },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(CdRadius.Control),
                ) { Text("Done") }
                Spacer(Modifier.height(20.dp))
            }
        }
    }
}

private fun specialKeyLabel(code: String): String = when (code) {
    "Escape" -> "Esc"
    "ArrowUp" -> "↑"
    "ArrowDown" -> "↓"
    "ArrowLeft" -> "←"
    "ArrowRight" -> "→"
    "Delete" -> "Del"
    "PageUp" -> "PgUp"
    "PageDown" -> "PgDn"
    else -> code
}
