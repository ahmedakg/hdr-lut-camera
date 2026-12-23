package com.ahmed.hdrlutcamera.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Slider
import androidx.compose.material.Switch
import androidx.compose.material.SwitchDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ahmed.hdrlutcamera.camera.CameraState
import com.ahmed.hdrlutcamera.camera.CaptureMode
import com.ahmed.hdrlutcamera.camera.ManualControls
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/** Callbacks from the Compose UI to the camera controller. */
interface CameraActions {
    fun onShutter()
    fun onToggleFlash()
    fun onCycleFormat()
    fun onSelectZoom(ratio: Float)
    fun onZoomBy(factor: Float)
    fun onFocus(nx: Float, ny: Float)
    fun onExposureCompensation(index: Int)
    fun onSetManual(controls: ManualControls)
    fun onSetManualEnabled(enabled: Boolean)
    fun onSetMode(mode: CaptureMode)
    fun onToggleZebra()
    fun onTogglePeaking()
    fun onToggleHistogram()
}

private val ACCENT = Color(0xFFFFD60A)
private val PANEL = Color(0x99000000)
private val LENS_PRESETS = listOf(0.5f, 1f, 2f, 5f)
private val TIMER_OPTIONS = listOf(0, 3, 10)

/**
 * Minimalist iPhone-style camera screen.
 *
 * Layout:
 *  - Top bar: flash, format pill (RAW / JPEG_R / BURST), timer, grid, histogram, mode chips.
 *  - Viewfinder: pinch-to-zoom, tap-to-focus with a reticle and a vertical exposure slider,
 *    live histogram, optional grid.
 *  - Bottom bar: 0.5x / 1x / 2x / 5x lens pills, haptic shutter, last thumbnail.
 *  - Swipe up (or tap the handle) opens the manual drawer: ISO, shutter speed, focus
 *    distance, white balance, zebra, focus peaking.
 */
@Composable
fun CameraScreen(
    state: CameraState,
    lastThumbnail: Bitmap?,
    preview: @Composable () -> Unit,
    actions: CameraActions
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var gridOn by remember { mutableStateOf(false) }
    var timerIndex by remember { mutableStateOf(0) }
    var countdown by remember { mutableStateOf(0) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var viewSize by remember { mutableStateOf(Size.Zero) }
    var drawerOpen by remember { mutableStateOf(false) }
    var shutterPressed by remember { mutableStateOf(false) }

    val shutterScale by animateFloatAsState(
        targetValue = if (shutterPressed || state.capturing) 0.86f else 1f,
        animationSpec = tween(90),
        label = "shutterScale"
    )

    LaunchedEffect(countdown) {
        if (countdown > 0) {
            delay(1000)
            if (countdown == 1) {
                countdown = 0
                actions.onShutter()
            } else {
                countdown -= 1
            }
        }
    }

    fun fireShutter() {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        shutterPressed = true
        val delaySeconds = TIMER_OPTIONS[timerIndex]
        if (delaySeconds > 0) {
            countdown = delaySeconds
        } else {
            actions.onShutter()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // Live viewfinder (GL surface) with pinch zoom and tap-to-focus.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { viewSize = Size(it.width.toFloat(), it.height.toFloat()) }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (viewSize.width > 0f && viewSize.height > 0f) {
                            val nx = offset.x / viewSize.width
                            val ny = offset.y / viewSize.height
                            focusPoint = offset
                            actions.onFocus(nx, ny)
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, zoomChange, _ ->
                        if (abs(zoomChange - 1f) > 0.001f) {
                            actions.onZoomBy(zoomChange)
                        }
                    }
                }
        ) {
            preview()
            if (gridOn) {
                GridOverlay()
            }
            if (state.histogramEnabled) {
                HistogramOverlay(
                    histogram = state.histogram,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 14.dp, top = 86.dp)
                )
            }
            focusPoint?.let { point ->
                FocusReticleWithExposure(
                    point = point,
                    state = state,
                    onExposure = { actions.onExposureCompensation(it) },
                    onClear = { focusPoint = null },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Countdown number in the middle of the screen.
        if (countdown > 0) {
            Text(
                text = countdown.toString(),
                color = Color.White,
                fontSize = 96.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // ----- Top bar -----
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = 12.dp, start = 10.dp, end = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                PillButton(
                    text = "⚡",
                    selected = state.flashOn,
                    enabled = state.supportsFlash,
                    onClick = { actions.onToggleFlash() }
                )
                PillButton(text = state.format.pill, selected = true, onClick = { actions.onCycleFormat() })
                PillButton(
                    text = if (TIMER_OPTIONS[timerIndex] == 0) "TIMER" else "${TIMER_OPTIONS[timerIndex]}s",
                    selected = TIMER_OPTIONS[timerIndex] > 0,
                    onClick = { timerIndex = (timerIndex + 1) % TIMER_OPTIONS.size }
                )
                PillButton(text = "GRID", selected = gridOn, onClick = { gridOn = !gridOn })
                PillButton(
                    text = "HIST",
                    selected = state.histogramEnabled,
                    onClick = { actions.onToggleHistogram() }
                )
            }
            if (state.supportedModes.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (mode in state.supportedModes) {
                        val selected = mode == state.mode
                        val color by animateColorAsState(
                            targetValue = if (selected) ACCENT else Color.White,
                            label = "modeColor"
                        )
                        Text(
                            text = mode.title,
                            color = color,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { actions.onSetMode(mode) }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        // ----- Manual drawer (swipe up from the bottom or tap the handle) -----
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = 0.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedVisibility(visible = drawerOpen) {
                ManualDrawer(state = state, actions = actions)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .draggable(
                        state = rememberDraggableState { delta ->
                            if (delta < -18f) drawerOpen = true
                            if (delta > 18f) drawerOpen = false
                        },
                        orientation = Orientation.Vertical
                    )
                    .pointerInput(Unit) { detectTapGestures { drawerOpen = !drawerOpen } }
                    .padding(vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(44.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0x88FFFFFF))
                )
            }
        }

        // ----- Bottom bar -----
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Lens pills: 0.5x / 1x / 2x / 5x.
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(22.dp))
                    .background(PANEL)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (preset in LENS_PRESETS) {
                    val selected = abs(state.zoomRatio - preset) < 0.06f
                    val bg by animateColorAsState(
                        targetValue = if (selected) Color(0x33FFFFFF) else Color.Transparent,
                        label = "lensPill"
                    )
                    val fg by animateColorAsState(
                        targetValue = if (selected) ACCENT else Color.White,
                        label = "lensText"
                    )
                    Text(
                        text = presetLabel(preset),
                        color = fg,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(bg)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                actions.onSelectZoom(preset)
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Last thumbnail.
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x33FFFFFF))
                        .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    val thumb = lastThumbnail
                    if (thumb != null) {
                        Image(
                            bitmap = thumb.asImageBitmap(),
                            contentDescription = "Last photo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                // Haptic shutter button with instant press animation.
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .graphicsLayer {
                            scaleX = shutterScale
                            scaleY = shutterScale
                        }
                        .clip(CircleShape)
                        .background(Color.White)
                        .border(4.dp, Color(0xCCFFFFFF), CircleShape)
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    shutterPressed = true
                                    tryAwaitRelease()
                                    shutterPressed = false
                                },
                                onTap = { fireShutter() }
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(60.dp)
                            .clip(CircleShape)
                            .background(
                                if (state.capturing) Color(0xFFFFD60A) else Color.White
                            )
                    )
                }

                // Quick manual toggle placeholder keeps the shutter centred.
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(PANEL)
                        .clickable { drawerOpen = !drawerOpen },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (state.manual.enabled) "M" else "M",
                        color = if (state.manual.enabled) ACCENT else Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun PillButton(
    text: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Text(
        text = text,
        color = if (selected) ACCENT else Color.White,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(PANEL)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 11.dp, vertical = 8.dp)
    )
}

private fun presetLabel(preset: Float): String {
    return if (preset == 0.5f) ".5x" else "${preset.toInt()}x"
}

@Composable
private fun GridOverlay() {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val c = Color(0x88FFFFFF)
        for (i in 1..2) {
            drawLine(c, Offset(w * i / 3f, 0f), Offset(w * i / 3f, h), strokeWidth = 1.5f)
            drawLine(c, Offset(0f, h * i / 3f), Offset(w, h * i / 3f), strokeWidth = 1.5f)
        }
    }
}

@Composable
private fun HistogramOverlay(histogram: List<Int>, modifier: Modifier = Modifier) {
    val maxValue = (histogram.maxOrNull() ?: 0).coerceAtLeast(1)
    Canvas(
        modifier = modifier
            .width(128.dp)
            .height(44.dp)
            .background(PANEL, RoundedCornerShape(8.dp))
    ) {
        if (histogram.isEmpty()) return@Canvas
        val barWidth = size.width / histogram.size
        for (i in histogram.indices) {
            val v = histogram[i].toFloat() / maxValue.toFloat()
            val barHeight = v.coerceIn(0f, 1f) * size.height
            drawRect(
                color = Color(0xFFE8E8E8),
                topLeft = Offset(i * barWidth, size.height - barHeight),
                size = Size(barWidth, barHeight)
            )
        }
    }
}

/** Focus reticle at the tapped point plus a vertical exposure-bias slider next to it. */
@Composable
private fun FocusReticleWithExposure(
    point: Offset,
    state: CameraState,
    onExposure: (Int) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .size(64.dp)
                .graphicsLayer {
                    translationX = point.x - 32.dp.toPx()
                    translationY = point.y - 32.dp.toPx()
                }
        ) {
            val c = Color(0xFFFFD60A)
            val arm = 14.dp.toPx()
            val s = size.width
            drawLine(c, Offset(0f, 0f), Offset(arm, 0f), 2.5f)
            drawLine(c, Offset(0f, 0f), Offset(0f, arm), 2.5f)
            drawLine(c, Offset(s, 0f), Offset(s - arm, 0f), 2.5f)
            drawLine(c, Offset(s, 0f), Offset(s, arm), 2.5f)
            drawLine(c, Offset(0f, s), Offset(arm, s), 2.5f)
            drawLine(c, Offset(0f, s), Offset(0f, s - arm), 2.5f)
            drawLine(c, Offset(s, s), Offset(s - arm, s), 2.5f)
            drawLine(c, Offset(s, s), Offset(s, s - arm), 2.5f)
        }

        // Vertical exposure-bias slider next to the reticle.
        val min = state.minExposureCompensation
        val max = state.maxExposureCompensation
        if (max > min) {
            Column(
                modifier = Modifier.graphicsLayer {
                    translationX = (point.x - 55.dp.toPx()).coerceAtLeast(12.dp.toPx())
                    translationY = (point.y + 34.dp.toPx()).coerceAtMost(size.height - 190.dp.toPx())
                },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = String.format(java.util.Locale.US, "%+.1f", evSteps(state)),
                    color = ACCENT,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Slider(
                    value = state.exposureCompensation.toFloat(),
                    onValueChange = { onExposure(it.toInt()) },
                    valueRange = min.toFloat()..max.toFloat(),
                    steps = (max - min - 1).coerceAtLeast(0),
                    modifier = Modifier
                        .width(150.dp)
                        .graphicsLayer { rotationZ = 270f }
                )
                Text(
                    text = "EV",
                    color = Color.White,
                    fontSize = 10.sp
                )
            }
        }
    }
}

private fun evSteps(state: CameraState): Float {
    return state.exposureCompensation.toFloat()
}

/** Swipe-up panel with ISO, shutter, focus, white balance and overlay toggles. */
@Composable
private fun ManualDrawer(state: CameraState, actions: CameraActions) {
    val manual = state.manual
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
            .background(Color(0xE6000000))
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Manual controls", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Switch(
                checked = manual.enabled,
                onCheckedChange = { actions.onSetManualEnabled(it) },
                colors = SwitchDefaults.colors(checkedThumbColor = ACCENT, checkedTrackColor = Color(0x66FFD60A))
            )
        }

        ManualSlider(
            label = "ISO",
            valueText = manual.iso.toString(),
            value = manual.iso.toFloat(),
            range = state.isoRange.first.toFloat()..state.isoRange.last.toFloat(),
            enabled = manual.enabled,
            onChange = { actions.onSetManual(manual.copy(iso = it.toInt())) }
        )

        // Shutter speed uses a log scale between the sensor's exposure range limits.
        val minNs = state.exposureTimeRangeNs.first.toDouble().coerceAtLeast(1.0)
        val maxNs = state.exposureTimeRangeNs.last.toDouble().coerceAtLeast(minNs + 1.0)
        val currentLog = log10(manual.exposureTimeNs.toDouble().coerceIn(minNs, maxNs))
        ManualSlider(
            label = "SHUTTER",
            valueText = formatShutter(manual.exposureTimeNs),
            value = currentLog.toFloat(),
            range = log10(minNs).toFloat()..log10(maxNs).toFloat(),
            enabled = manual.enabled,
            onChange = { v ->
                val ns = 10.0.pow(v.toDouble()).toLong()
                actions.onSetManual(manual.copy(exposureTimeNs = ns))
            }
        )

        val maxFocus = state.maxFocusDistance.coerceAtLeast(0.01f)
        ManualSlider(
            label = "FOCUS",
            valueText = if (manual.focusDistance <= 0.01f) "∞" else String.format(
                java.util.Locale.US,
                "%.2f m",
                1f / manual.focusDistance
            ),
            value = manual.focusDistance,
            range = 0f..maxFocus,
            enabled = manual.enabled,
            onChange = { actions.onSetManual(manual.copy(focusDistance = it)) }
        )

        ManualSlider(
            label = "WB",
            valueText = "${manual.whiteBalanceKelvin} K",
            value = manual.whiteBalanceKelvin.toFloat(),
            range = 2000f..9000f,
            enabled = manual.enabled,
            onChange = { actions.onSetManual(manual.copy(whiteBalanceKelvin = it.toInt())) }
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            ToggleChip("ZEBRA", state.zebra) { actions.onToggleZebra() }
            ToggleChip("PEAKING", state.peaking) { actions.onTogglePeaking() }
            ToggleChip("HISTOGRAM", state.histogramEnabled) { actions.onToggleHistogram() }
        }
    }
}

@Composable
private fun ManualSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onChange: (Float) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = Color(0xFFBDBDBD),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.width(62.dp)
        )
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            valueRange = range,
            enabled = enabled,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = valueText,
            color = if (enabled) ACCENT else Color(0xFF8A8A8A),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.width(64.dp)
        )
    }
}

@Composable
private fun ToggleChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) Color.Black else Color.White,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) ACCENT else Color(0x33FFFFFF))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

private fun formatShutter(ns: Long): String {
    val seconds = ns / 1_000_000_000.0
    return if (seconds >= 0.5) {
        String.format(java.util.Locale.US, "%.1fs", seconds)
    } else {
        "1/${(1.0 / seconds).toInt().coerceAtLeast(1)}s"
    }
}
