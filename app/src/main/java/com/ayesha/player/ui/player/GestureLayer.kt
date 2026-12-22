package com.ayesha.player.ui.player

import android.content.Context
import android.os.SystemClock
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ayesha.player.core.theme.AppTheme
import com.ayesha.player.core.util.DurationFormatter
import com.ayesha.player.data.prefs.SeekAnimation
import com.ayesha.player.playback.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * player_gesture_layer.dart. Two detectors on the same area:
 *  - taps: tap toggles controls, double-tap seeks (left/right half), long-press = 2x while held;
 *  - drags: after 15 dp, horizontal = scrub, vertical = brightness (left) / volume (right);
 *    two fingers = pinch zoom (with a 150 ms cooldown so the lifting finger can't start a swipe).
 * A committed drag consumes its events, which cancels the pending tap / long-press.
 *
 * After a double-tap seek, each further tap within [CHAIN_MS] seeks again right away, as on
 * YouTube, and the label adds the jumps up.
 *
 * Sizes come from the pointer scope, not the composition: these detectors are set up once, and a
 * width captured then went stale after a rotation (taps on part of one half went the wrong way).
 */
@Composable
fun GestureLayer(
    controller: PlayerController,
    locked: Boolean,
    seekInterval: Int,
    holdFastForward: Boolean,
    seekFeel: SeekFeel,
    /** Where the video is drawn, in window pixels; the seek feedback covers only that picture. */
    videoBounds: () -> Rect?,
    content: @Composable () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val seekTick = rememberSeekTick()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val seekFx = remember { SeekFeedback() }
    var holdActive by remember { mutableStateOf(false) }
    var pinchCooldown by remember { mutableStateOf(false) }
    val currentLocked by rememberUpdatedState(locked)
    val currentInterval by rememberUpdatedState(seekInterval)
    val currentHaptics by rememberUpdatedState(seekFeel.haptics)
    val slopPx = with(density) { 15.dp.toPx() }
    val currentVideoBounds by rememberUpdatedState(videoBounds)
    // This layer's position in the window, to bring the video's window bounds into its own pixels.
    // Plain values: only read when a seek tap happens, nothing draws from them.
    val origin = remember { floatArrayOf(0f, 0f) }

    Box(Modifier.fillMaxSize().onGloballyPositioned { val p = it.positionInWindow(); origin[0] = p.x; origin[1] = p.y }) {
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    // The press under way was taken as a seek tap (see onPress): its tap, double
                    // tap and long press are then ignored.
                    var pressSeeked = false
                    fun seekTap(pos: Offset) {
                        val forward = pos.x >= size.width / 2f
                        val step = currentInterval
                        // Where the jump starts: the label shows how far the run has really moved.
                        val from = controller.engine.value?.currentPositionMs ?: return
                        val landing = controller.seekRelative(if (forward) step else -step, revealControls = false) ?: return
                        // A light tick per jump (unless switched off), so a run of taps is felt as well as seen.
                        if (currentHaptics) seekTick()
                        // The tapped half of the video picture (not of the screen): the feedback
                        // stays off the black bars. The whole half of the screen until the video
                        // has been laid out.
                        val screen = Rect(0f, 0f, size.width.toFloat(), size.height.toFloat())
                        val video = currentVideoBounds()?.translate(-origin[0], -origin[1])?.intersect(screen)
                            ?.takeIf { it.width >= 1f && it.height >= 1f } ?: screen
                        val box = if (forward) Rect(video.center.x, video.top, video.right, video.bottom) else Rect(video.left, video.top, video.center.x, video.bottom)
                        seekFx.tap(forward, from, landing, pos - box.topLeft, box, scope)
                    }
                    detectTapGestures(
                        onTap = {
                            if (pressSeeked) return@detectTapGestures
                            val s = controller.state.value
                            if (s.controlsVisible) controller.hideControls() else controller.showControls()
                        },
                        onDoubleTap = { pos ->
                            if (!currentLocked && !pressSeeked) seekTap(pos)
                        },
                        onLongPress = {
                            if (currentLocked || pressSeeked) return@detectTapGestures
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            holdActive = true
                            controller.startHoldFastForward()
                        },
                        onPress = { pos ->
                            // In a run of seek taps, each tap seeks on touch: no waiting for a double tap.
                            pressSeeked = !currentLocked && seekFx.continuesRun()
                            if (pressSeeked) seekTap(pos)
                            tryAwaitRelease()
                            if (holdActive) {
                                holdActive = false
                                controller.endHoldFastForward()
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (currentLocked || pinchCooldown) return@awaitEachGesture
                        val start = down.position
                        var pinching = false
                        var committed = false
                        var seekSwipe = false
                        var seekStartProgress = 0f
                        var baseZoom = 1f
                        var zoomAcc = 1f
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2 || pinching) {
                                if (!pinching) {
                                    pinching = true
                                    baseZoom = controller.state.value.zoomScale
                                    zoomAcc = 1f
                                    // A second finger means pinch, not hold or swipe.
                                    if (holdActive) {
                                        holdActive = false
                                        controller.endHoldFastForward()
                                    }
                                    if (committed && seekSwipe) controller.endSeek(controller.state.value.seekValue)
                                    if (committed && !seekSwipe) controller.endSwipe()
                                    committed = false
                                }
                                if (pressed.size >= 2) {
                                    zoomAcc *= event.calculateZoom()
                                    controller.setZoomScale(baseZoom * zoomAcc)
                                }
                                event.changes.forEach { it.consume() }
                                continue
                            }
                            if (holdActive) continue // Fast-forwarding: ignore movement until release.
                            val c = pressed.first()
                            val d = c.position - start
                            if (!committed) {
                                if (abs(d.x) <= slopPx && abs(d.y) <= slopPx) continue
                                committed = true
                                seekSwipe = abs(d.x) > abs(d.y)
                                if (seekSwipe) {
                                    seekStartProgress = controller.state.value.progress
                                    controller.beginSeek(seekStartProgress)
                                    controller.showControls()
                                } else {
                                    controller.startSwipe(start.x, size.width.toFloat())
                                }
                            }
                            c.consume()
                            if (seekSwipe) {
                                val dur = controller.state.value.durationMs
                                if (dur > 0) {
                                    // Flutter: 300 ms per logical pixel.
                                    val deltaMs = (d.x / density.density) * 300f
                                    val newMs = (seekStartProgress * dur + deltaMs).coerceIn(0f, dur.toFloat())
                                    controller.updateSeek(newMs / dur)
                                }
                            } else {
                                // IgnoreConsumed: c was consumed just above, and positionChange() reports zero
                                // movement for a consumed change: brightness / volume never moved.
                                controller.updateSwipe(c.positionChangeIgnoreConsumed().y, size.height.toFloat())
                            }
                        }
                        if (pinching) {
                            pinchCooldown = true
                            scope.launch {
                                delay(150)
                                pinchCooldown = false
                            }
                        } else if (committed) {
                            if (seekSwipe) controller.endSeek(controller.state.value.seekValue) else controller.endSwipe()
                        }
                    }
                },
        ) {
            content()
        }

        seekFx.forward?.let { forward ->
            val box = seekFx.box
            Box(
                Modifier
                    .offset { IntOffset(box.left.roundToInt(), box.top.roundToInt()) }
                    .size(with(density) { box.width.toDp() }, with(density) { box.height.toDp() }),
            ) {
                when (seekFeel.animation) {
                    SeekAnimation.Glow -> GlowFlash(seekFx, forward)
                    SeekAnimation.Streak -> StreakFlash(seekFx, forward)
                }
            }
        }

        if (holdFastForward) {
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 16.dp)
                    .background(Color(0xB8000000), RoundedCornerShape(20.dp))
                    .border(1.dp, Color(0x1AFFFFFF), RoundedCornerShape(20.dp))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.FastForward, null, Modifier.size(16.dp), tint = Color.White)
                Spacer(Modifier.width(6.dp))
                Text("2×", style = TextStyle(color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.W700, fontFamily = FontFamily.Monospace))
            }
        }
    }
}

// ── Seek feedback ("Glow") ───────────────────────────────────────────────────

/** After a seek tap, how long a further tap keeps seeking (and the feedback stays up). */
private const val CHAIN_MS = 700L
private const val PULSE_MS = 550
private const val FADE_IN_MS = 100
private const val FADE_OUT_MS = 250

/** The new number rolls up into place over this part of the pulse. */
private const val ROLL_MS = 320

/**
 * How deep Glow's arc cuts in: half the width, but no more than 30 % of the height, so the curve
 * looks alike in a wide landscape half, a tall portrait one and a narrow column (a tall, narrow
 * half used to get an almost straight edge).
 */
private fun glowArcDepth(w: Float, h: Float) = minOf(w * 0.5f, h * 0.3f)

/** One sweep of the streaming chevrons. */
private const val STREAM_MS = 600L

/**
 * A run of seek taps: which side, how far in all, where it lands, and the animations. The
 * animations are read only while drawing, so nothing recomposes per frame; the label recomposes
 * once per tap.
 */
@Stable
private class SeekFeedback {
    /** The side shown; null while hidden. */
    var forward by mutableStateOf<Boolean?>(null)
        private set

    /** Seconds jumped in this run, as shown. */
    var total by mutableIntStateOf(0)
        private set

    /** Where the last jump aims. */
    var landingMs by mutableLongStateOf(0L)
        private set

    /** The last tap, relative to [box]: where its ripple starts. */
    var tapAt = Offset.Zero
        private set

    /** Where the feedback is drawn, in the gesture area's pixels: the tapped half of the video. */
    var box by mutableStateOf(Rect.Zero)
        private set

    /** The overlay's opacity. */
    val shown = Animatable(0f)

    /** 0 -> 1 after each tap: the ripple, the rim's flash and the number's roll. */
    val pulse = Animatable(1f)

    // The run itself, updated at once (the shown values follow in [tap]'s coroutine).
    private var runSide: Boolean? = null
    /** How far the run has really moved: each jump's actual distance, added up (not taps times the step). */
    private var runMovedMs = 0L
    private var runUntil = 0L
    private var job: Job? = null

    /** A tap now continues the run, so it seeks without waiting for a double tap. */
    fun continuesRun() = SystemClock.uptimeMillis() < runUntil

    fun tap(forward: Boolean, fromMs: Long, landingMs: Long, at: Offset, box: Rect, scope: CoroutineScope) {
        // Same side while still showing: the same run. Other side, or a new run: start from here.
        // Measured, not counted: at 0:15, three taps back say "−15s" (the video can't go further).
        if (runSide != forward) runMovedMs = 0
        // Each jump as it really went: playback between taps isn't counted, a clamped one counts its part.
        runMovedMs += abs(landingMs - fromMs)
        runSide = forward
        runUntil = SystemClock.uptimeMillis() + CHAIN_MS
        val total = ((runMovedMs + 500) / 1000).toInt()
        job?.cancel()
        job = scope.launch {
            pulse.snapTo(0f)
            // Shown together with the pulse's restart: no frame has the new number before its roll.
            this@SeekFeedback.forward = forward
            this@SeekFeedback.total = total
            this@SeekFeedback.landingMs = landingMs
            tapAt = at
            this@SeekFeedback.box = box
            launch { pulse.animateTo(1f, tween(PULSE_MS, easing = LinearEasing)) }
            // Already up when the run continues: no restart, so nothing jumps.
            shown.animateTo(1f, tween(FADE_IN_MS))
            delay((runUntil - SystemClock.uptimeMillis()).coerceAtLeast(0))
            shown.animateTo(0f, tween(FADE_OUT_MS))
            this@SeekFeedback.forward = null
            runSide = null
        }
    }
}

private val SeekPill = Color(0x52000000)

private val SeekNumberStyle = TextStyle(
    color = Color.White,
    fontSize = 24.sp,
    fontWeight = FontWeight.W800,
    letterSpacing = (-0.3).sp,
    shadow = Shadow(Color(0x73000000), blurRadius = 8f),
)
private val SeekUnitStyle = SeekNumberStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.W700, letterSpacing = 0.sp)
private val SeekLandingStyle = TextStyle(
    color = Color(0xD9FFFFFF),
    fontSize = 12.sp,
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.W500,
    shadow = Shadow(Color(0x80000000), blurRadius = 6f),
)

/**
 * "Glow": a tinted half whose curved inner edge lights up on each tap, a ripple from the tap,
 * chevrons streaming the jump's way while the run lasts, the total rolling up like an odometer
 * ("+30s") and the time it lands on.
 */
@Composable
private fun GlowFlash(fx: SeekFeedback, forward: Boolean) {
    // The inner side is half an ellipse spanning the full height, so the tint ends in one smooth
    // arc toward the middle of the screen however tall the half is. (Rounded corners sized to the
    // width made it a tall strip with straight sides when the phone is held upright.)
    val shape = remember(forward) {
        GenericShape { size, _ ->
            val w = size.width
            val h = size.height
            val rx = glowArcDepth(w, h)
            if (forward) {
                moveTo(w, 0f)
                lineTo(rx, 0f)
                arcTo(Rect(0f, 0f, 2 * rx, h), 270f, -180f, false)
                lineTo(w, h)
            } else {
                moveTo(0f, 0f)
                lineTo(w - rx, 0f)
                arcTo(Rect(w - 2 * rx, 0f, w, h), 270f, 180f, false)
                lineTo(0f, h)
            }
            close()
        }
    }
    // Stronger toward the screen edge.
    val tint = remember(forward) {
        val inner = Color(0x0FFFFFFF)
        val outer = Color(0x2EFFFFFF)
        Brush.horizontalGradient(if (forward) listOf(inner, outer) else listOf(outer, inner))
    }
    val chevron = if (forward) Icons.Rounded.ChevronRight else Icons.Rounded.ChevronLeft
    val dir = if (forward) 1f else -1f

    // The chevrons' clock, 0..1 per sweep, for as long as the overlay is up. Frame-driven, so it
    // waits for each frame even with animations turned off; read only while drawing.
    val stream = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameMillis { it }
        while (true) {
            withFrameMillis { now -> stream.floatValue = ((now - start) % STREAM_MS) / STREAM_MS.toFloat() }
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = fx.shown.value
                clip = true
                this.shape = shape
            }
            .background(tint)
            .drawWithCache {
                // The curved inner edge (the shape's rounded side), drawn for the forward half and
                // mirrored for the other. Its strokes are centred on the edge: the clip keeps the
                // inner half, so they read as a rim with a glow inside it.
                val rx = glowArcDepth(size.width, size.height)
                val edge = Path().apply {
                    moveTo(rx, 0f)
                    arcTo(Rect(0f, 0f, 2 * rx, size.height), 270f, -180f, false)
                }
                val wide = Stroke(28.dp.toPx())
                val mid = Stroke(14.dp.toPx())
                val line = Stroke(4.dp.toPx())
                onDrawBehind {
                    val p = fx.pulse.value
                    val rest = 1f - p
                    if (p < 1f) {
                        val grow = 1f - rest * rest
                        val center = fx.tapAt
                        drawCircle(Color.White, radius = size.minDimension * 0.12f + size.maxDimension * 0.5f * grow, center = center, alpha = 0.14f * rest)
                    }
                    // Flashes on each tap, then rests at a soft glow.
                    val rim = 0.3f + 0.7f * rest * rest
                    scale(dir, 1f) {
                        drawPath(edge, Color.White, alpha = 0.06f * rim, style = wide)
                        drawPath(edge, Color.White, alpha = 0.12f * rim, style = mid)
                        drawPath(edge, Color.White, alpha = 0.9f * rim, style = line)
                    }
                }
            },
    ) {
        // Scaled to the area (bigger in a wide landscape half, smaller in a narrow column) and kept
        // clear of the arc and the edges.
        Column(
            Modifier.align(Alignment.Center).padding(12.dp).scaleToArea(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(width = 72.dp, height = 28.dp), contentAlignment = Alignment.Center) {
                for (i in 0..2) {
                    Icon(
                        chevron,
                        null,
                        Modifier.size(28.dp).graphicsLayer {
                            // A wave in the jump's direction: each chevron brightens and drifts on in turn.
                            val ph = ((stream.floatValue - i / 3f) % 1f + 1f) % 1f
                            translationX = dir * ((i - 1) * 14f + (-5f + 12f * ph)) * density
                            alpha = if (ph < 0.45f) 0.2f + 0.8f * ph / 0.45f else 1f - 0.8f * (ph - 0.45f) / 0.55f
                        },
                        tint = Color.White,
                    )
                }
            }
            // One block on a soft dark pill, readable over any picture or the video's own subtitles.
            Column(
                Modifier.background(SeekPill, RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row {
                    Text(if (fx.total == 0) "" else if (forward) "+" else "−", Modifier.alignByBaseline(), style = SeekNumberStyle)
                    // The odometer: each new total rolls up from below into a clipped window.
                    Box(Modifier.alignByBaseline().clipToBounds()) {
                        Text(
                            fx.total.toString(),
                            Modifier.graphicsLayer {
                                val k = (fx.pulse.value * PULSE_MS / ROLL_MS).coerceAtMost(1f)
                                val e = 1f - (1f - k) * (1f - k) * (1f - k)
                                translationY = (1f - e) * size.height * 0.8f
                                alpha = e
                            },
                            style = SeekNumberStyle,
                        )
                    }
                    // On the number's baseline, not floating below it.
                    Text("s", Modifier.alignByBaseline().padding(start = 2.dp), style = SeekUnitStyle)
                }
                Text("→ " + DurationFormatter.formatMs(fx.landingMs), style = SeekLandingStyle)
            }
        }
    }
}

/** One of Streak's speed lines: height (fraction of the area), length, and start after the tap. */
private class StreakLine(val top: Float, val lengthDp: Float, val delayMs: Int)

private val StreakLines = listOf(
    StreakLine(0.18f, 120f, 0),
    StreakLine(0.30f, 170f, 60),
    StreakLine(0.41f, 90f, 20),
    StreakLine(0.63f, 150f, 90),
    StreakLine(0.74f, 110f, 40),
    StreakLine(0.86f, 160f, 100),
)

/** How long one speed line takes to cross. */
private const val STREAK_LINE_MS = 450f

/** The total's slide-in, with a slight overshoot. */
private const val PUSH_MS = 400
private val PushEasing = CubicBezierEasing(0.22f, 1.2f, 0.36f, 1f)

private val StreakNumberStyle = TextStyle(
    color = Color.White,
    fontSize = 56.sp,
    lineHeight = 60.sp,
    fontWeight = FontWeight.W800,
    fontStyle = FontStyle.Italic,
    letterSpacing = (-2).sp,
    shadow = Shadow(Color(0x80000000), offset = Offset(0f, 4f), blurRadius = 12f),
)
private val StreakUnitStyle = TextStyle(
    color = Color.White,
    fontSize = 13.sp,
    fontWeight = FontWeight.W700,
    letterSpacing = 1.5.sp,
    shadow = Shadow(Color(0x80000000), blurRadius = 8f),
)

/**
 * "Streak": speed lines shoot across in the jump's direction on each tap, and a big slanted
 * total ("+20 SEC") slides in beside an accent fast-forward mark.
 */
@Composable
private fun StreakFlash(fx: SeekFeedback, forward: Boolean) {
    val accent = AppTheme.colors.accent
    val dir = if (forward) 1f else -1f
    // Stronger toward the screen edge; a straight edge, unlike Glow's arc.
    val tint = remember(forward) {
        val clear = Color(0x00FFFFFF)
        val edge = Color(0x1FFFFFFF)
        Brush.horizontalGradient(if (forward) listOf(clear, edge) else listOf(edge, clear))
    }

    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = fx.shown.value
                clip = true
            }
            .background(tint)
            .drawWithCache {
                val thick = 2.dp.toPx()
                val corner = CornerRadius(thick / 2)
                // A faded tail behind a bright head, one brush per length, built once per size.
                val lines = StreakLines.map { l ->
                    val len = l.lengthDp.dp.toPx()
                    Triple(l, len, Brush.horizontalGradient(listOf(Color(0x00FFFFFF), Color(0xE6FFFFFF)), startX = 0f, endX = len))
                }
                onDrawBehind {
                    val p = fx.pulse.value
                    if (p >= 1f) return@onDrawBehind
                    val elapsed = p * PULSE_MS
                    // Drawn for a forward jump and mirrored for a backward one.
                    scale(dir, 1f) {
                        for ((l, len, brush) in lines) {
                            val t = ((elapsed - l.delayMs) / STREAK_LINE_MS).coerceIn(0f, 1f)
                            if (t <= 0f || t >= 1f) continue
                            val e = 1f - (1f - t) * (1f - t) * (1f - t)
                            val x = -0.45f * size.width + e * 1.5f * size.width
                            val a = if (t < 0.2f) 0.9f * t / 0.2f else 0.9f * (1f - (t - 0.2f) / 0.8f)
                            translate(x, l.top * size.height) {
                                drawRoundRect(brush, size = Size(len, thick), cornerRadius = corner, alpha = a)
                            }
                        }
                    }
                }
            },
    ) {
        Row(
            Modifier.align(Alignment.Center).padding(horizontal = 12.dp).shrinkToFit(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // The mark goes on the outer side, pointing the way of the jump: "◀◀ −20" and
            // "+20 SEC ▶▶", so the two sides mirror each other.
            val mark = @Composable {
                Icon(
                    if (forward) Icons.Rounded.FastForward else Icons.Rounded.FastRewind,
                    null,
                    Modifier.size(32.dp).graphicsLayer {
                        // Pops on each tap and settles.
                        val k = (fx.pulse.value * PULSE_MS / PUSH_MS).coerceAtMost(1f)
                        val s = 1f + 0.35f * (1f - k) * (1f - k)
                        scaleX = s
                        scaleY = s
                    },
                    tint = accent,
                )
            }
            if (!forward) mark()
            Row(
                Modifier.graphicsLayer {
                    // Slides in from behind, in the jump's direction.
                    val k = (fx.pulse.value * PULSE_MS / PUSH_MS).coerceAtMost(1f)
                    val e = PushEasing.transform(k)
                    translationX = -dir * 26.dp.toPx() * (1f - e)
                    alpha = (0.2f + 0.8f * e).coerceIn(0f, 1f)
                },
            ) {
                Text((if (fx.total == 0) "" else if (forward) "+" else "−") + fx.total, Modifier.alignByBaseline(), style = StreakNumberStyle)
                Text("SEC", Modifier.alignByBaseline().padding(start = 4.dp), style = StreakUnitStyle)
            }
            if (forward) mark()
        }
    }
}

fun seekIcon(forward: Boolean, seconds: Int): ImageVector = if (forward) {
    when {
        seconds <= 5 -> Icons.Rounded.Forward5
        seconds <= 10 -> Icons.Rounded.Forward10
        else -> Icons.Rounded.Forward30
    }
} else {
    when {
        seconds <= 5 -> Icons.Rounded.Replay5
        seconds <= 10 -> Icons.Rounded.Replay10
        else -> Icons.Rounded.Replay30
    }
}

/** 15 s has no Material icon: fast-forward/rewind glyph with "15" under it (as in the Flutter build). */
@Composable
fun SeekIconContent(forward: Boolean, seconds: Int, big: Boolean, tint: Color = Color.White) {
    if (seconds == 15) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(if (forward) Icons.Rounded.FastForward else Icons.Rounded.FastRewind, null, Modifier.size(if (big) 32.dp else 22.dp), tint = tint)
            Text("15", style = TextStyle(color = tint, fontSize = if (big) 12.sp else 9.sp, fontWeight = FontWeight.Bold, lineHeight = 10.sp))
        }
    } else {
        Icon(seekIcon(forward, seconds), null, Modifier.size(if (big) 44.dp else 28.dp), tint = tint)
    }
}

/**
 * A short, firm buzz for each seek tap. The view's haptic constants were too faint or did nothing
 * on older and budget phones (the "segment tick" only exists from Android 14), so this drives the
 * vibrator directly. The in-app switch decides whether it runs.
 *
 * Filed as media vibration, not touch: phones with system touch vibration turned off scaled a
 * touch one to nothing (seen on a vivo running Android 12), and the in-app switch already says
 * whether the user wants it.
 */
@Composable
private fun rememberSeekTick(): () -> Unit {
    val context = LocalContext.current
    return remember(context) {
        @Suppress("DEPRECATION") // VibratorManager is API 31+; this still returns the default vibrator.
        val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        val effect = VibrationEffect.createOneShot(SEEK_TICK_MS, VibrationEffect.DEFAULT_AMPLITUDE)
        val tick: () -> Unit = {
            if (vibrator?.hasVibrator() == true) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= 33) {
                        vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                    }
                }
            }
        }
        tick
    }
}

private const val SEEK_TICK_MS = 25L

/**
 * Lays the content out at its natural width and, when that's wider than the space (half of an
 * upright phone, a large system font, "+120"), scales it down to fit instead of cutting it off.
 */
private fun Modifier.shrinkToFit(): Modifier = layout { measurable, constraints ->
    val p = measurable.measure(constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity))
    val avail = if (constraints.hasBoundedWidth) constraints.maxWidth else p.width
    val scale = if (p.width > avail && p.width > 0) avail.toFloat() / p.width else 1f
    val w = minOf(p.width, avail)
    layout(w, p.height) {
        p.placeWithLayer((w - p.width) / 2, 0) {
            scaleX = scale
            scaleY = scale
        }
    }
}

/**
 * Glow's content at a size that suits its area: scaled with the area's smaller side (200 dp reads
 * as 1x, kept within 0.8x-1.3x), then shrunk further if it would still not fit.
 */
private fun Modifier.scaleToArea(): Modifier = layout { measurable, constraints ->
    val p = measurable.measure(Constraints())
    val availW = if (constraints.hasBoundedWidth) constraints.maxWidth else p.width
    val availH = if (constraints.hasBoundedHeight) constraints.maxHeight else p.height
    val wanted = (minOf(availW, availH) / 200.dp.toPx()).coerceIn(0.8f, 1.3f)
    val fit = minOf(wanted, if (p.width > 0) availW.toFloat() / p.width else wanted, if (p.height > 0) availH.toFloat() / p.height else wanted)
    val w = (p.width * fit).toInt().coerceAtMost(availW)
    val h = (p.height * fit).toInt().coerceAtMost(availH)
    layout(w, h) {
        p.placeWithLayer((w - p.width) / 2, (h - p.height) / 2) {
            scaleX = fit
            scaleY = fit
        }
    }
}
