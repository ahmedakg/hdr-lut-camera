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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ahmed.hdrlutcamera.PhotoStyle
import com.ahmed.hdrlutcamera.StyleSettings
import com.ahmed.hdrlutcamera.camera.CameraState
import com.ahmed.hdrlutcamera.camera.CaptureMode
import com.ahmed.hdrlutcamera.camera.ManualControls
import com.ahmed.hdrlutcamera.camera.ShootingMode
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

/** Callbacks from the Compose UI to the camera controller. */
interface CameraActions {
    fun onShutter()
    fun onToggleFlash()
    fun onCycleFormat()
    fun onCycleVideoQuality()
    fun onToggleVideoHdr()
    fun onToggleVideoLog()
    fun onToggleActionMode()
    fun onToggleLock()
    fun onPauseResumeRecording()
    fun onSelectZoom(ratio: Float)
    fun onZoomBy(factor: Float)
    fun onFocus(nx: Float, ny: Float)
    fun onExposureCompensation(index: Int)
    fun onSetManual(controls: ManualControls)
    fun onSetManualEnabled(enabled: Boolean)
    fun onSetCaptureMode(mode: CaptureMode)
    fun onSetShootingMode(mode: ShootingMode)
    fun onSetStyle(settings: StyleSettings)
    fun onToggleZebra()
    fun onTogglePeaking()
    fun onToggleHistogram()
}

private val ACCENT = Color(0xFFFFD60A)
private val RECORD_RED = Color(0xFFFF3B30)
private val PANEL = Color(0x99000000)
private val LENS_PRESETS = listOf(0.5f, 1f, 2f, 5f)
private val TIMER_OPTIONS = listOf(0, 3, 10)

private enum class DrawerTab { MANUAL, STYLES }

/**
 * Minimalist iPhone-style camera screen.
 *
 * Layout:
 *  - Top bar:
 *      PHOTO: flash, format pill (RAW / JPEG_R / BURST), timer, grid, histogram, lock, mode chips.
 *      VIDEO: flash/torch, quality pill (4K30 / 4K60 / 1080P), HDR, LOG, ACTION, histogram, lock.
 *    While recording, a red timer badge (MM:SS) appears beneath the top bar.
 *  - Viewfinder: pinch-to-zoom, tap-to-focus with a reticle and a vertical exposure slider,
 *    live histogram, optional grid.
 *  - Bottom drawer (above the bottom bar): swipe up or tap the handle / M / STYLE button for
 *    Manual controls (ISO, shutter, focus, WB, zebra, peaking, histogram) or Photographic Styles
 *    (presets + Tone & Warmth sliders).
 *  - Bottom bar: 0.5x / 1x / 2x / 5x lens pills, PHOTO/VIDEO switch, haptic shutter (or red
 *    record/stop button), last thumbnail, and M (or Pause/Resume while recording).
 */
@Composable
fun CameraScreen(
    state: CameraState,
    lastThumbnail: Bitmap?,
    preview: @Composable () -> Unit,
    actions: CameraActions,
    banner: String? = null
) {
    val haptic = LocalHapticFeedback.current
    val isVideo = state.shootingMode == ShootingMode.VIDEO

    var gridOn by remember { mutableStateOf(false) }
    var timerIndex by remember { mutableStateOf(0) }
    var countdown by remember { mutableStateOf(0) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var viewSize by remember { mutableStateOf(Size.Zero) }
    var drawerOpen by remember { mutableStateOf(false) }
    var drawerTab by remember { mutableStateOf(DrawerTab.MANUAL) }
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

    LaunchedEffect(state.recording) {
        if (state.recording) {
            drawerOpen = false
        }
    }

    fun fireShutter() {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        shutterPressed = true
        val delaySeconds = if (isVideo || state.recording) 0 else TIMER_OPTIONS[timerIndex]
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
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(start = 14.dp, top = 96.dp)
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
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(top = 8.dp, start = 10.dp, end = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                PillButton(
                    text = "⚡",
                    selected = state.flashOn,
                    enabled = state.supportsFlash,
                    onClick = { actions.onToggleFlash() }
                )
                if (isVideo) {
                    PillButton(
                        text = state.videoQuality.pill,
                        selected = true,
                        enabled = !state.recording,
                        onClick = { actions.onCycleVideoQuality() }
                    )
                    PillButton(
                        text = "HDR",
                        selected = state.videoHdr,
                        enabled = !state.recording && state.supportsVideoHdr,
                        onClick = { actions.onToggleVideoHdr() }
                    )
                    PillButton(
                        text = "LOG",
                        selected = state.videoLog,
                        enabled = !state.recording,
                        onClick = { actions.onToggleVideoLog() }
                    )
                    PillButton(
                        text = "ACTION",
                        selected = state.actionMode,
                        enabled = !state.recording && state.supportsActionMode,
                        onClick = { actions.onToggleActionMode() }
                    )
                } else {
                    PillButton(
                        text = state.format.pill,
                        selected = true,
                        onClick = { actions.onCycleFormat() }
                    )
                    PillButton(
                        text = if (TIMER_OPTIONS[timerIndex] == 0) "TIMER" else "${TIMER_OPTIONS[timerIndex]}s",
                        selected = TIMER_OPTIONS[timerIndex] > 0,
                        onClick = { timerIndex = (timerIndex + 1) % TIMER_OPTIONS.size }
                    )
                    PillButton(text = "GRID", selected = gridOn, onClick = { gridOn = !gridOn })
                }
                PillButton(
                    text = "LOCK",
                    selected = state.locked,
                    onClick = { actions.onToggleLock() }
                )
                PillButton(
                    text = "HIST",
                    selected = state.histogramEnabled,
                    onClick = { actions.onToggleHistogram() }
                )
            }

            if (state.recording) {
                Spacer(modifier = Modifier.height(8.dp))
                RecordingBadge(
                    elapsedSec = state.recordingElapsedSec,
                    paused = state.recordingPaused
                )
            } else if (!isVideo && state.supportedModes.size > 1) {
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
                                .clickable { actions.onSetCaptureMode(mode) }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        // In-app message banner, below the top bar.
        if (banner != null) {
            Text(
                text = banner,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(top = 96.dp, start = 24.dp, end = 24.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xE6000000))
                    .padding(horizontal = 16.dp, vertical = 9.dp)
            )
        }

        // ----- Bottom bar + swipe-up drawer -----
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(bottom = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedVisibility(visible = drawerOpen && !state.recording) {
                ControlDrawer(
                    state = state,
                    activeTab = drawerTab,
                    onSelectTab = { drawerTab = it },
                    actions = actions
                )
            }

            // Drawer handle.
            if (!state.recording) {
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
                        .padding(vertical = 8.dp),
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

            Spacer(modifier = Modifier.height(10.dp))

            // PHOTO / VIDEO mode switcher.
            if (!state.recording) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (mode in ShootingMode.entries) {
                        val selected = mode == state.shootingMode
                        Text(
                            text = mode.label,
                            color = if (selected) ACCENT else Color(0xCCFFFFFF),
                            fontSize = 12.sp,
                            letterSpacing = 1.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    actions.onSetShootingMode(mode)
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 34.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Last thumbnail (or quick Styles toggle when idle).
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
                            contentDescription = "Last capture",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }

                // Haptic shutter / video record-stop button with instant press animation.
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .graphicsLayer {
                            scaleX = shutterScale
                            scaleY = shutterScale
                        }
                        .clip(CircleShape)
                        .background(Color.Transparent)
                        .border(4.dp, Color(0xEEFFFFFF), CircleShape)
                        .pointerInput(isVideo, state.recording) {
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
                    val innerSize = if (state.recording) 30.dp else 60.dp
                    val innerShape = if (state.recording) RoundedCornerShape(7.dp) else CircleShape
                    val innerColor = when {
                        isVideo -> RECORD_RED
                        state.capturing -> ACCENT
                        else -> Color.White
                    }
                    Box(
                        modifier = Modifier
                            .size(innerSize)
                            .clip(innerShape)
                            .background(innerColor)
                    )
                }

                // Pause/Resume while recording, or quick Manual/Styles drawer button when idle.
                if (state.recording) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(PANEL)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                actions.onPauseResumeRecording()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (state.recordingPaused) "▶" else "⏸",
                            color = ACCENT,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(PANEL)
                            .clickable { drawerOpen = !drawerOpen },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (drawerTab == DrawerTab.STYLES) "S" else "M",
                            color = if (state.manual.enabled || drawerOpen) ACCENT else Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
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
    val textColor = when {
        !enabled -> Color(0x66FFFFFF)
        selected -> ACCENT
        else -> Color.White
    }
    Text(
        text = text,
        color = textColor,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(PANEL)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 11.dp, vertical = 8.dp)
    )
}

@Composable
private fun RecordingBadge(elapsedSec: Int, paused: Boolean) {
    val minutes = elapsedSec / 60
    val seconds = elapsedSec % 60
    val label = String.format(java.util.Locale.US, "%02d:%02d", minutes, seconds)
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (paused) PANEL else RECORD_RED)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (paused) ACCENT else Color.White)
        )
        Text(
            text = if (paused) "PAUSED $label" else label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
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

/** Swipe-up panel with MANUAL (ISO, shutter, focus, WB, overlays) and STYLES (Photographic Styles). */
@Composable
private fun ControlDrawer(
    state: CameraState,
    activeTab: DrawerTab,
    onSelectTab: (DrawerTab) -> Unit,
    actions: CameraActions
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
            .background(Color(0xE6000000))
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DrawerTabButton(
                label = "MANUAL",
                selected = activeTab == DrawerTab.MANUAL,
                onClick = { onSelectTab(DrawerTab.MANUAL) }
            )
            Spacer(modifier = Modifier.width(12.dp))
            DrawerTabButton(
                label = "STYLES",
                selected = activeTab == DrawerTab.STYLES,
                onClick = { onSelectTab(DrawerTab.STYLES) }
            )
        }

        if (activeTab == DrawerTab.MANUAL) {
            ManualDrawerContent(state = state, actions = actions)
        } else {
            StylesDrawerContent(style = state.style, onSetStyle = actions::onSetStyle)
        }
    }
}

@Composable
private fun DrawerTabButton(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) Color.Black else Color.White,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) ACCENT else Color(0x33FFFFFF))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 6.dp)
    )
}

@Composable
private fun StylesDrawerContent(style: StyleSettings, onSetStyle: (StyleSettings) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = style.style.label,
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Reset",
            color = ACCENT,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .clickable { onSetStyle(StyleSettings(style = style.style, tone = 0f, warmth = 0f)) }
                .padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (preset in PhotoStyle.entries) {
            ToggleChip(preset.label, selected = style.style == preset) {
                onSetStyle(style.copy(style = preset))
            }
        }
    }

    ManualSlider(
        label = "TONE",
        valueText = String.format(java.util.Locale.US, "%+d", (style.tone * 100).toInt()),
        value = style.tone,
        range = -1f..1f,
        enabled = true,
        onChange = { onSetStyle(style.copy(tone = it)) }
    )

    ManualSlider(
        label = "WARMTH",
        valueText = String.format(java.util.Locale.US, "%+d", (style.warmth * 100).toInt()),
        value = style.warmth,
        range = -1f..1f,
        enabled = true,
        onChange = { onSetStyle(style.copy(warmth = it)) }
    )
}

@Composable
private fun ManualDrawerContent(state: CameraState, actions: CameraActions) {
    val manual = state.manual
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
