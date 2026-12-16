package com.nuvio.app

import androidx.compose.runtime.MonotonicFrameClock
import com.nuvio.app.features.player.desktop.DesktopHostOs
import java.awt.Canvas
import java.awt.event.InputEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine

class MacosAdaptiveWheelScrollTest {

    private class ManualFrameClock : MonotonicFrameClock {
        private var timeNanos = 1_000_000_000L
        private val waiters = mutableListOf<Pair<(Long) -> Any?, Continuation<Any?>>>()

        override suspend fun <R> withFrameNanos(onFrame: (frameTimeNanos: Long) -> R): R =
            suspendCancellableCoroutine { cont ->
                @Suppress("UNCHECKED_CAST")
                val entry = (onFrame as (Long) -> Any?) to (cont as Continuation<Any?>)
                waiters += entry
                cont.invokeOnCancellation { waiters.remove(entry) }
            }

        fun advanceFrame(deltaMs: Double) {
            timeNanos += (deltaMs * 1_000_000.0).toLong()
            val current = waiters.toList()
            waiters.clear()
            for ((callback, cont) in current) {
                cont.resume(callback(timeNanos))
            }
        }
    }

    private val component = Canvas()

    private fun wheel(
        whenMs: Long,
        precise: Double,
        whole: Int = kotlin.math.round(precise).toInt(),
        modifiers: Int = 0,
        scrollType: Int = MouseWheelEvent.WHEEL_UNIT_SCROLL,
        scrollAmount: Int = 1,
    ) = MouseWheelEvent(
        component,
        MouseEvent.MOUSE_WHEEL,
        whenMs,
        modifiers,
        100,
        200,
        100,
        200,
        0,
        false,
        scrollType,
        scrollAmount,
        whole,
        precise,
    )

    @Test
    fun discreteSpacedWheelIsSmoothedWithExactTotalDistance() {
        val clock = ManualFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + clock)
        val emitted = mutableListOf<MouseWheelEvent>()
        val controller = MacosAdaptiveWheelController(
            scope = scope,
            dispatchImmediate = { emitted += it },
            dispatchDeferred = { emitted += it },
            isComponentActive = { true },
            pointerLocationOnScreen = { null },
        )

        // First impulse passes straight through and starts frame-rate calibration.
        controller.handle(wheel(whenMs = 0L, precise = 5.8, whole = 6))
        assertEquals(1, emitted.size)
        assertIsNot<InterpolatedMouseWheelEvent>(emitted.single())

        // Advance 4 frames at 60 Hz so calibration observes 16.67 ms.
        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }

        // Second spaced impulse (67 ms later, same direction) splits into 4 slices.
        emitted.clear()
        controller.handle(wheel(whenMs = 67L, precise = 6.2, whole = 6))
        assertEquals(1, emitted.size)
        assertIs<InterpolatedMouseWheelEvent>(emitted[0])
        assertEquals(0, emitted[0].wheelRotation)

        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }

        assertEquals(4, emitted.size)
        assertTrue(emitted.all { it is InterpolatedMouseWheelEvent && it.wheelRotation == 0 })
        val total = emitted.sumOf { it.preciseWheelRotation }
        assertEquals(6.2, total, 1e-6)
        assertTrue(emitted.all { it.preciseWheelRotation in 1.4..1.7 })
        scope.cancel()
    }

    @Test
    fun continuousTrackpadAndMagicMouseEventsPassUntouched() {
        val clock = ManualFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + clock)
        val emitted = mutableListOf<MouseWheelEvent>()
        val controller = MacosAdaptiveWheelController(
            scope = scope,
            dispatchImmediate = { emitted += it },
            dispatchDeferred = { emitted += it },
            isComponentActive = { true },
            pointerLocationOnScreen = { null },
        )

        // 60 Hz continuous stream (16 ms intervals) must never interpolate.
        for (i in 0 until 20) {
            val ev = wheel(whenMs = i * 16L, precise = 1.5, whole = if (i % 2 == 0) 1 else 2)
            controller.handle(ev)
        }
        assertEquals(20, emitted.size)
        assertTrue(emitted.none { it is InterpolatedMouseWheelEvent })

        // High-precision zero whole rotation events must also stay untouched.
        emitted.clear()
        for (i in 0 until 10) {
            controller.handle(wheel(whenMs = 1000L + i * 33L, precise = 0.4, whole = 0))
        }
        assertEquals(10, emitted.size)
        assertTrue(emitted.none { it is InterpolatedMouseWheelEvent })
        scope.cancel()
    }

    @Test
    fun modifierAndBlockScrollEventsPassThroughWithoutCancellingVerticalPending() {
        val clock = ManualFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + clock)
        val emitted = mutableListOf<MouseWheelEvent>()
        val controller = MacosAdaptiveWheelController(
            scope = scope,
            dispatchImmediate = { emitted += it },
            dispatchDeferred = { emitted += it },
            isComponentActive = { true },
            pointerLocationOnScreen = { null },
        )

        controller.handle(wheel(whenMs = 0L, precise = 5.8, whole = 6))
        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }

        emitted.clear()
        controller.handle(wheel(whenMs = 67L, precise = 6.2, whole = 6))
        // Interleaved Shift (horizontal) and Ctrl wheel events must pass untouched.
        val shiftEv = wheel(whenMs = 80L, precise = 2.0, whole = 2, modifiers = InputEvent.SHIFT_DOWN_MASK)
        val ctrlEv = wheel(whenMs = 82L, precise = 1.0, whole = 1, modifiers = InputEvent.CTRL_DOWN_MASK)
        controller.handle(shiftEv)
        controller.handle(ctrlEv)

        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }

        val verticalTotal = emitted.filter { !it.isShiftDown && !it.isControlDown }.sumOf { it.preciseWheelRotation }
        assertEquals(6.2, verticalTotal, 1e-6)
        assertTrue(emitted.any { it === shiftEv })
        assertTrue(emitted.any { it === ctrlEv })
        scope.cancel()
    }

    @Test
    fun reversalFlushesPendingSeparatelyBeforeOriginalOppositeEvent() {
        val clock = ManualFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + clock)
        val emitted = mutableListOf<MouseWheelEvent>()
        val controller = MacosAdaptiveWheelController(
            scope = scope,
            dispatchImmediate = { emitted += it },
            dispatchDeferred = { emitted += it },
            isComponentActive = { true },
            pointerLocationOnScreen = { null },
        )

        controller.handle(wheel(whenMs = 0L, precise = 5.8, whole = 6))
        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }
        controller.handle(wheel(whenMs = 67L, precise = 5.8, whole = 6))
        clock.advanceFrame(1000.0 / 60.0) // startFrame
        clock.advanceFrame(1000.0 / 60.0) // second slice

        emitted.clear()
        val reverseEvent = wheel(whenMs = 92L, precise = -5.2, whole = -5)
        controller.handle(reverseEvent)

        // Pending remainder is flushed first (so bounds can reject it), followed by the raw opposite event.
        assertEquals(2, emitted.size)
        assertIs<InterpolatedMouseWheelEvent>(emitted[0])
        assertTrue(emitted[0].preciseWheelRotation > 0.0)
        assertEquals(reverseEvent, emitted[1])

        // No extra slices after the reversal.
        emitted.clear()
        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }
        assertTrue(emitted.isEmpty())
        scope.cancel()
    }

    @Test
    fun unconsumedSliceStopsRemainingAnimation() {
        val clock = ManualFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + clock)
        val emitted = mutableListOf<MouseWheelEvent>()
        lateinit var controller: MacosAdaptiveWheelController
        controller = MacosAdaptiveWheelController(
            scope = scope,
            dispatchImmediate = {
                emitted += it
                controller.onFinalScroll(it, consumed = false)
            },
            dispatchDeferred = {
                emitted += it
                controller.onFinalScroll(it, consumed = false)
            },
            isComponentActive = { true },
            pointerLocationOnScreen = { null },
        )

        controller.handle(wheel(whenMs = 0L, precise = 5.8, whole = 6))
        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }
        emitted.clear()

        controller.handle(wheel(whenMs = 67L, precise = 5.8, whole = 6))
        repeat(4) { clock.advanceFrame(1000.0 / 60.0) }

        assertEquals(1, emitted.size)
        scope.cancel()
    }

    @Test
    fun disabledOnNonMacOsHosts() {
        if (DesktopHostOs.current != DesktopHostOs.MACOS) {
            assertFalse(isMacosAdaptiveWheelEnabled())
        }
    }

    @Test
    fun worksAt120HzWithoutDroppingSmallNotches() {
        val clock = ManualFrameClock()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + clock)
        val emitted = mutableListOf<MouseWheelEvent>()
        val controller = MacosAdaptiveWheelController(
            scope = scope,
            dispatchImmediate = { emitted += it },
            dispatchDeferred = { emitted += it },
            isComponentActive = { true },
            pointerLocationOnScreen = { null },
        )

        controller.handle(wheel(whenMs = 0L, precise = 1.0, whole = 1))
        repeat(10) { clock.advanceFrame(1000.0 / 120.0) }

        emitted.clear()
        controller.handle(wheel(whenMs = 83L, precise = 1.0, whole = 1))
        repeat(12) { clock.advanceFrame(1000.0 / 120.0) }

        assertTrue(emitted.size >= 8, "Expected at least 8 slices at 120 Hz, got ${emitted.size}")
        assertEquals(1.0, emitted.sumOf { it.preciseWheelRotation }, 1e-6)
        assertTrue(emitted.all { abs(it.preciseWheelRotation) >= 0.06 })
        scope.cancel()
    }
}
