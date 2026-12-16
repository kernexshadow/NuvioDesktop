package com.nuvio.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.awtEventOrNull
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import com.nuvio.app.features.player.desktop.DesktopHostOs
import java.awt.AWTEvent
import java.awt.Component
import java.awt.EventQueue
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.event.WindowEvent
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sign
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private var macosWheelQueue: MacosAdaptiveWheelEventQueue? = null

internal fun isMacosAdaptiveWheelEnabled(): Boolean {
    if (DesktopHostOs.current != DesktopHostOs.MACOS) return false
    if (System.getProperty("nuvio.macos.adaptiveWheel")?.equals("false", ignoreCase = true) == true) return false
    if (System.getenv("NUVIO_MACOS_ADAPTIVE_WHEEL")?.equals("false", ignoreCase = true) == true) return false
    return true
}

internal fun installMacosAdaptiveWheelScroll() {
    if (!isMacosAdaptiveWheelEnabled()) return
    if (macosWheelQueue != null) return
    runCatching {
        val queue = MacosAdaptiveWheelEventQueue()
        Toolkit.getDefaultToolkit().systemEventQueue.push(queue)
        macosWheelQueue = queue
    }
}

internal class InterpolatedMouseWheelEvent(
    template: MouseWheelEvent,
    whenMs: Long,
    stepRotation: Double,
    val animationId: Long,
    x: Int = template.x,
    y: Int = template.y,
    xOnScreen: Int = template.xOnScreen,
    yOnScreen: Int = template.yOnScreen,
) : MouseWheelEvent(
    template.component,
    template.id,
    whenMs,
    template.modifiersEx,
    x,
    y,
    xOnScreen,
    yOnScreen,
    template.clickCount,
    template.isPopupTrigger,
    WHEEL_UNIT_SCROLL,
    1,
    // Whole rotation = 0 makes Compose's macOS ScrollConfig classify the
    // slice as precise so it applies immediately on the current frame.
    0,
    stepRotation,
)

private data class MacosWheelBinding(
    val window: Window,
    val controller: MacosAdaptiveWheelController,
)

internal class MacosAdaptiveWheelEventQueue : EventQueue() {
    @Volatile
    private var binding: MacosWheelBinding? = null

    fun attach(window: Window, controller: MacosAdaptiveWheelController) {
        binding = MacosWheelBinding(window, controller)
    }

    fun detach(controller: MacosAdaptiveWheelController) {
        if (binding?.controller === controller) {
            binding = null
        }
    }

    fun dispatchDirect(event: MouseWheelEvent) {
        super.dispatchEvent(event)
    }

    public override fun dispatchEvent(event: AWTEvent) {
        val active = binding
        if (active == null) {
            super.dispatchEvent(event)
            return
        }
        when (event) {
            is WindowEvent -> {
                if ((event.id == WindowEvent.WINDOW_DEACTIVATED || event.id == WindowEvent.WINDOW_LOST_FOCUS) &&
                    event.window === active.window
                ) {
                    active.controller.stop()
                }
                super.dispatchEvent(event)
            }
            is MouseWheelEvent -> {
                if (event !is InterpolatedMouseWheelEvent &&
                    event.id == MouseEvent.MOUSE_WHEEL &&
                    belongsToWindow(event.component, active.window)
                ) {
                    active.controller.handle(event)
                } else {
                    super.dispatchEvent(event)
                }
            }
            is MouseEvent -> {
                if (event.id == MouseEvent.MOUSE_PRESSED && belongsToWindow(event.component, active.window)) {
                    active.controller.stop()
                }
                super.dispatchEvent(event)
            }
            else -> super.dispatchEvent(event)
        }
    }

    private fun belongsToWindow(component: Component?, window: Window): Boolean {
        var current: Window? = when (component) {
            null -> null
            is Window -> component
            else -> SwingUtilities.getWindowAncestor(component)
        }
        while (current != null) {
            if (current === window) return true
            current = current.owner
        }
        return false
    }
}

// On macOS, Compose classifies any fractional MouseWheelEvent as high-precision
// and applies the entire delta in a single frame. Discrete mouse wheels with
// macOS scroll acceleration often emit fractional rotations at 10-40 Hz, causing
// a jump-and-pause cadence while trackpads/Magic Mouse emit continuous streams
// at 60-120 Hz. Smooth only spaced discrete vertical wheel impulses by splitting
// them into frame-paced precise wheel slices through the normal AWT/Compose path,
// leaving continuous/touch gestures, modifiers, nested scroll, and other OSes
// untouched.
internal class MacosAdaptiveWheelController(
    private val scope: CoroutineScope,
    private val dispatchImmediate: (MouseWheelEvent) -> Unit,
    private val dispatchDeferred: (MouseWheelEvent) -> Unit = dispatchImmediate,
    private val isComponentActive: (Component) -> Boolean = { it.isShowing },
    private val pointerLocationOnScreen: () -> Point? = { runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull() },
) {
    private var lastTime = -10_000L
    private var continuousUntil = -10_000L
    private var lastRotation = 0.0
    private var lastComponent: Component? = null
    private var frameMs = 1000.0 / 60.0
    private var pending = 0.0
    private var activeAnimationId = 0L
    private var movement: Job? = null
    private var calibration: Job? = null
    private var immediateUnconsumed = false

    fun stop() {
        movement?.cancel()
        movement = null
        calibration?.cancel()
        calibration = null
        pending = 0.0
        activeAnimationId++
        lastTime = -10_000L
        continuousUntil = -10_000L
        lastRotation = 0.0
        lastComponent = null
    }

    fun onFinalScroll(event: MouseWheelEvent, consumed: Boolean) {
        if (event is InterpolatedMouseWheelEvent && !consumed && event.animationId == activeAnimationId) {
            immediateUnconsumed = true
            movement?.cancel()
            movement = null
            pending = 0.0
        }
    }

    fun handle(event: MouseWheelEvent) {
        if (event is InterpolatedMouseWheelEvent) {
            dispatchImmediate(event)
            return
        }
        if (event.isShiftDown || event.isControlDown || event.isMetaDown || event.isAltDown ||
            event.scrollType != MouseWheelEvent.WHEEL_UNIT_SCROLL || event.scrollAmount != 1
        ) {
            dispatchImmediate(event)
            return
        }
        val rotation = event.preciseWheelRotation
        if (rotation == 0.0 || !rotation.isFinite()) {
            dispatchImmediate(event)
            return
        }
        val component = event.component
        if (lastComponent != null && lastComponent !== component) {
            stop()
        }
        lastComponent = component

        val time = event.`when`
        val interval = time - lastTime
        val sameDirection = lastRotation * rotation > 0.0
        lastRotation = rotation
        lastTime = time

        if (interval > MAX_INTERVAL_MS && abs(rotation) >= MIN_DISCRETE_ROTATION) {
            calibration?.cancel()
            calibration = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val start = withFrameNanos { it }
                val observed = (withFrameNanos { it } - start) / 1e6
                if (observed in 4.0..20.0) frameMs = observed
            }
        }
        if (interval < MIN_INTERVAL_MS || abs(rotation) < MIN_DISCRETE_ROTATION || event.wheelRotation == 0) {
            continuousUntil = time + CONTINUOUS_HOLD_MS
        }

        val smooth = interval in MIN_INTERVAL_MS..MAX_INTERVAL_MS && time >= continuousUntil && sameDirection
        if (!smooth) {
            movement?.cancel()
            movement = null
            val remaining = pending
            pending = 0.0
            val flushId = ++activeAnimationId
            if (abs(remaining) >= 1e-6) {
                dispatchImmediate(InterpolatedMouseWheelEvent(event, time, remaining, flushId))
            }
            dispatchImmediate(event)
            return
        }

        val total = rotation + pending
        movement?.cancel()
        movement = null
        val animationId = ++activeAnimationId

        val durationMs = interval.toDouble().coerceAtMost(MAX_DURATION_MS)
        if (abs(total) < 2.0 * MIN_STEP_ROTATION) {
            pending = 0.0
            dispatchImmediate(InterpolatedMouseWheelEvent(event, time, total, animationId))
            return
        }

        val firstPortion = (frameMs / durationMs).coerceIn(0.08, 0.50)
        var firstStep = total * firstPortion
        if (abs(firstStep) < MIN_STEP_ROTATION) {
            firstStep = sign(total) * MIN_STEP_ROTATION
        }
        if (abs(total - firstStep) < MIN_STEP_ROTATION) {
            pending = 0.0
            dispatchImmediate(InterpolatedMouseWheelEvent(event, time, total, animationId))
            return
        }

        pending = total - firstStep
        immediateUnconsumed = false
        dispatchImmediate(InterpolatedMouseWheelEvent(event, time, firstStep, animationId))
        if (immediateUnconsumed) {
            pending = 0.0
            return
        }

        val firstMs = frameMs
        val totalForAnimation = total
        movement = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val startFrame = withFrameNanos { it }
            var prevFrame = startFrame
            while (pending != 0.0 && animationId == activeAnimationId) {
                val now = withFrameNanos { it }
                if (animationId != activeAnimationId || !isComponentActive(component)) {
                    if (animationId == activeAnimationId) pending = 0.0
                    break
                }
                val dt = (now - prevFrame) / 1e6
                if (dt in 4.0..20.0) frameMs = dt
                prevFrame = now
                val elapsedMs = (now - startFrame) / 1e6
                val portion = ((firstMs + elapsedMs) / durationMs).coerceIn(0.0, 1.0)
                val targetRemaining = if (portion >= 0.999) 0.0 else totalForAnimation * (1.0 - portion)
                val nextRemaining = if (abs(targetRemaining) < MIN_STEP_ROTATION) 0.0 else targetRemaining
                val step = pending - nextRemaining
                if (nextRemaining != 0.0 && abs(step) < MIN_STEP_ROTATION) {
                    continue
                }
                if (abs(step) < 1e-6) break
                pending = nextRemaining
                immediateUnconsumed = false
                dispatchDeferred(buildSlice(event, component, time + elapsedMs.roundToLong(), step, animationId))
                if (immediateUnconsumed) {
                    pending = 0.0
                    break
                }
            }
        }
    }

    private fun buildSlice(
        template: MouseWheelEvent,
        component: Component,
        whenMs: Long,
        step: Double,
        animationId: Long,
    ): InterpolatedMouseWheelEvent {
        val screen = pointerLocationOnScreen()
        if (screen != null && component.isShowing) {
            val local = Point(screen)
            SwingUtilities.convertPointFromScreen(local, component)
            if (component.contains(local)) {
                return InterpolatedMouseWheelEvent(
                    template = template,
                    whenMs = whenMs,
                    stepRotation = step,
                    animationId = animationId,
                    x = local.x,
                    y = local.y,
                    xOnScreen = screen.x,
                    yOnScreen = screen.y,
                )
            }
        }
        return InterpolatedMouseWheelEvent(template, whenMs, step, animationId)
    }

    private companion object {
        const val MIN_INTERVAL_MS = 24L
        const val MAX_INTERVAL_MS = 110L
        const val MAX_DURATION_MS = 100.0
        const val CONTINUOUS_HOLD_MS = 125L
        const val MIN_DISCRETE_ROTATION = 0.8
        const val MIN_STEP_ROTATION = 0.06
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.macosAdaptiveWheelScroll(window: Window): Modifier {
    if (!isMacosAdaptiveWheelEnabled()) return this
    val scope = rememberCoroutineScope()
    val controller = remember(window, scope) {
        MacosAdaptiveWheelController(
            scope = scope,
            dispatchImmediate = { event ->
                val queue = macosWheelQueue
                if (queue != null) {
                    queue.dispatchDirect(event)
                } else {
                    Toolkit.getDefaultToolkit().systemEventQueue.postEvent(event)
                }
            },
            dispatchDeferred = { event ->
                Toolkit.getDefaultToolkit().systemEventQueue.postEvent(event)
            },
        )
    }
    DisposableEffect(window, controller) {
        installMacosAdaptiveWheelScroll()
        macosWheelQueue?.attach(window, controller)
        onDispose {
            controller.stop()
            macosWheelQueue?.detach(controller)
        }
    }
    return onPointerEvent(PointerEventType.Scroll, PointerEventPass.Final) { event ->
        val source = event.awtEventOrNull as? MouseWheelEvent ?: return@onPointerEvent
        val change = event.changes.singleOrNull() ?: return@onPointerEvent
        controller.onFinalScroll(source, change.isConsumed)
    }
}
