package io.github.hyperpill.anim

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ColorOsSpringTest {

    private val dt120Hz = 1f / 120f

    private fun runUntilSettled(
        spring: Spring1D,
        dt: Float = dt120Hz,
        maxSteps: Int = 600
    ): Int {
        for (step in 1..maxSteps) {
            val running = spring.step(dt)
            assertTrue("value must stay finite at step $step", spring.value.isFinite())
            assertTrue("velocity must stay finite at step $step", spring.velocity.isFinite())
            if (!running) return step
        }
        return -1
    }

    @Test
    fun springSpec_matchesColorOs17FormulaAndPresets() {
        val defaultNotif = SpringSpec(bounce = 0.11f, response = 0.30f)
        assertEquals(438.65f, defaultNotif.stiffness, 0.01f)
        assertEquals(0.89f, defaultNotif.dampingRatio, 1e-4f)

        val hScroll = SpringSpec(bounce = 0.40f, response = 0.30f)
        assertEquals(438.65f, hScroll.stiffness, 0.01f)
        assertEquals(0.60f, hScroll.dampingRatio, 1e-4f)

        val overdamped = SpringSpec(bounce = -0.40f, response = 0.35f)
        assertEquals(322.27f, overdamped.stiffness, 0.01f)
        assertEquals(1.40f, overdamped.dampingRatio, 1e-4f)

        // Verify all named presets
        assertEquals(322.27f, ColorOsSpring.PRESS_ENTER.stiffness, 0.01f)
        assertEquals(1.00f, ColorOsSpring.PRESS_ENTER.dampingRatio, 1e-4f)
        assertEquals(438.65f, ColorOsSpring.PRESS_EXIT.stiffness, 0.01f)
        assertEquals(0.82f, ColorOsSpring.PRESS_EXIT.dampingRatio, 1e-4f)
        assertEquals(438.65f, ColorOsSpring.H_SCROLL.stiffness, 0.01f)
        assertEquals(0.60f, ColorOsSpring.H_SCROLL.dampingRatio, 1e-4f)
        assertEquals(322.27f, ColorOsSpring.WIDTH_MORPH.stiffness, 0.01f)
        assertEquals(0.72f, ColorOsSpring.WIDTH_MORPH.dampingRatio, 1e-4f)
        assertEquals(157.91f, ColorOsSpring.APPEAR_WIDTH.stiffness, 0.01f)
        assertEquals(0.60f, ColorOsSpring.APPEAR_WIDTH.dampingRatio, 1e-4f)
        assertEquals(322.27f, ColorOsSpring.CONTENT_OLD.stiffness, 0.01f)
        assertEquals(1.00f, ColorOsSpring.CONTENT_OLD.dampingRatio, 1e-4f)
        assertEquals(503.55f, ColorOsSpring.CONTENT_NEW.stiffness, 0.01f)
        assertEquals(1.00f, ColorOsSpring.CONTENT_NEW.dampingRatio, 1e-4f)
        assertEquals(438.65f, ColorOsSpring.AOD_PROGRESS.stiffness, 0.01f)
        assertEquals(1.00f, ColorOsSpring.AOD_PROGRESS.dampingRatio, 1e-4f)

        // Clamping guards on invalid response/bounce
        val clamped = SpringSpec(bounce = 1.5f, response = 0f)
        assertEquals(0.01f, clamped.safeResponse, 1e-6f)
        assertEquals(0.01f, clamped.dampingRatio, 1e-6f)
        assertTrue(clamped.stiffness.isFinite())

        // Velocity threshold matches COUISpringForce (valueThreshold * 62.5)
        val spring = Spring1D(initialValue = 0f, spec = ColorOsSpring.WIDTH_MORPH, valueThreshold = 0.5f)
        assertEquals(0.5f * 62.5f, spring.velocityThreshold, 1e-4f)
    }

    @Test
    fun spring1D_convergesAcrossAllThreeDampingRegimesAndHandlesInterruption() {
        // 1. Underdamped (zeta < 1): overshoots then settles
        val under = Spring1D(initialValue = 0f, spec = ColorOsSpring.H_SCROLL, valueThreshold = 0.05f)
        under.setTarget(100f)
        var maxUnder = Float.MIN_VALUE
        var underSettled = false
        for (i in 1..480) {
            val running = under.step(dt120Hz)
            if (under.value > maxUnder) maxUnder = under.value
            if (!running) {
                underSettled = true
                break
            }
        }
        assertTrue("underdamped spring should settle in finite time", underSettled)
        assertTrue("underdamped spring should overshoot target (max=$maxUnder)", maxUnder > 105f)
        assertTrue(under.isSettled)
        assertEquals(100f, under.value, 0f)
        assertEquals(0f, under.velocity, 0f)

        // 2. Critically damped (|zeta - 1| < 1e-4): monotonic, no overshoot
        val critical = Spring1D(initialValue = 0f, spec = ColorOsSpring.CONTENT_NEW, valueThreshold = 0.001f)
        critical.setTarget(1f)
        var prevCrit = 0f
        var critSettled = false
        for (i in 1..480) {
            val running = critical.step(dt120Hz)
            assertTrue("critically damped should not go backwards", critical.value >= prevCrit - 1e-6f)
            assertTrue("critically damped should not overshoot", critical.value <= 1.0001f)
            prevCrit = critical.value
            if (!running) {
                critSettled = true
                break
            }
        }
        assertTrue("critically damped spring should settle in finite time", critSettled)
        assertEquals(1f, critical.value, 0f)
        assertEquals(0f, critical.velocity, 0f)

        // 3. Overdamped (zeta > 1): monotonic, no overshoot
        val over = Spring1D(initialValue = 0f, spec = SpringSpec(-0.40f, 0.35f), valueThreshold = 0.001f)
        over.setTarget(1f)
        var prevOver = 0f
        var overSettled = false
        for (i in 1..600) {
            val running = over.step(dt120Hz)
            assertTrue("overdamped should not go backwards", over.value >= prevOver - 1e-6f)
            assertTrue("overdamped should not overshoot", over.value <= 1.0001f)
            prevOver = over.value
            if (!running) {
                overSettled = true
                break
            }
        }
        assertTrue("overdamped spring should settle in finite time", overSettled)
        assertEquals(1f, over.value, 0f)
        assertEquals(0f, over.velocity, 0f)

        // 4. Near-critical boundary values stay finite and settle cleanly
        for (zeta in listOf(0.99995f, 1.00005f, 0.999f, 1.001f)) {
            val edge = Spring1D(initialValue = 0f, stiffness = 400f, dampingRatio = zeta, valueThreshold = 0.001f)
            edge.setTarget(10f)
            val steps = runUntilSettled(edge, maxSteps = 600)
            assertTrue("near-critical zeta=$zeta should settle (steps=$steps)", steps > 0)
            assertEquals(10f, edge.value, 0f)
        }

        // 5. dt clamped at MAX_DT_SECONDS (0.032f)
        val lagBig = Spring1D(0f, ColorOsSpring.WIDTH_MORPH, valueThreshold = 0.01f).apply { setTarget(100f) }
        val lagCap = Spring1D(0f, ColorOsSpring.WIDTH_MORPH, valueThreshold = 0.01f).apply { setTarget(100f) }
        lagBig.step(5.0f)
        lagCap.step(ColorOsSpring.MAX_DT_SECONDS)
        assertEquals(lagCap.value, lagBig.value, 1e-6f)
        assertEquals(lagCap.velocity, lagBig.velocity, 1e-6f)

        // 6. Interruptible retargeting preserves value & velocity without jumps
        val interrupt = Spring1D(0f, ColorOsSpring.H_SCROLL, valueThreshold = 0.05f)
        interrupt.setTarget(100f)
        repeat(8) { interrupt.step(dt120Hz) }
        val midVal = interrupt.value
        val midVel = interrupt.velocity
        assertTrue("mid-flight value should be between 0 and 100", midVal > 0f && midVal < 100f)
        assertTrue("mid-flight velocity should be positive", midVel > 0f)

        interrupt.setTarget(-50f)
        assertEquals(midVal, interrupt.value, 0f)
        assertEquals(midVel, interrupt.velocity, 0f)
        assertTrue(runUntilSettled(interrupt, maxSteps = 480) > 0)
        assertEquals(-50f, interrupt.value, 0f)
        assertEquals(0f, interrupt.velocity, 0f)

        // setTargetWithVelocity preserves value and applies new velocity
        interrupt.setTarget(20f)
        interrupt.step(dt120Hz)
        val valBeforeVel = interrupt.value
        interrupt.setTargetWithVelocity(0f, 1200f, ColorOsSpring.H_SCROLL)
        assertEquals(valBeforeVel, interrupt.value, 0f)
        assertEquals(1200f, interrupt.velocity, 0f)
        assertTrue(runUntilSettled(interrupt, maxSteps = 480) > 0)
        assertEquals(0f, interrupt.value, 0f)

        // 7. Bounds clamp prevents overshoot past maxValue
        val bounded = Spring1D(0f, ColorOsSpring.H_SCROLL, valueThreshold = 0.05f)
        bounded.maxValue = 100f
        bounded.setTarget(100f)
        for (i in 1..480) {
            val running = bounded.step(dt120Hz)
            assertTrue("bounded spring must not exceed maxValue (val=${bounded.value})", bounded.value <= 100f)
            if (!running) break
        }
        assertFalse(!bounded.isSettled)
        assertEquals(100f, bounded.value, 0f)
    }

    @Test
    fun rubberBand_isMonotonicBoundedAndOddSymmetric() {
        val maxDist = 80f
        val ratio = ColorOsSpring.DEFAULT_RUBBER_BAND_RATIO

        // Zero and invalid inputs
        assertEquals(0f, ColorOsSpring.rubberBand(0f, ratio, maxDist), 0f)
        assertEquals(0f, ColorOsSpring.rubberBand(50f, ratio, 0f), 0f)
        assertEquals(0f, ColorOsSpring.rubberBand(50f, 0f, maxDist), 0f)

        // Exact reference value check: (1 - 1 / (100 * 0.55 / 100 + 1)) * 100
        val expected = (1f - 1f / 1.55f) * 100f
        assertEquals(expected, ColorOsSpring.rubberBand(100f, ratio, 100f), 1e-4f)

        // Monotonic, bounded, and odd symmetric
        var prev = 0f
        val offsets = listOf(1f, 5f, 20f, 60f, 120f, 300f, 1_000f, 10_000f, 1_000_000f)
        for (x in offsets) {
            val pos = ColorOsSpring.rubberBand(x, ratio, maxDist)
            val neg = ColorOsSpring.rubberBand(-x, ratio, maxDist)
            assertTrue("rubberBand($x) must be strictly increasing ($pos > $prev)", pos > prev)
            assertTrue("rubberBand($x) must stay below maxDist ($pos < $maxDist)", pos < maxDist)
            assertEquals("rubberBand must be odd symmetric at x=$x", -pos, neg, 1e-6f)
            assertTrue(abs(neg) < maxDist)
            prev = pos
        }
    }

    @Test
    fun morphPresets_matchColorOs17Formula() {
        assertEquals(194.96f, ColorOsSpring.MORPH_WIDTH.stiffness, 0.02f)
        assertEquals(0.70f, ColorOsSpring.MORPH_WIDTH.dampingRatio, 1e-4f)
        assertEquals(194.96f, ColorOsSpring.MORPH_HEIGHT.stiffness, 0.02f)
        assertEquals(1.00f, ColorOsSpring.MORPH_HEIGHT.dampingRatio, 1e-4f)
        assertEquals(322.27f, ColorOsSpring.MORPH_CORNER.stiffness, 0.02f)
        assertEquals(1.00f, ColorOsSpring.MORPH_CORNER.dampingRatio, 1e-4f)
        assertEquals(322.27f, ColorOsSpring.MORPH_TRANSLATION_Y.stiffness, 0.02f)
        assertEquals(0.75f, ColorOsSpring.MORPH_TRANSLATION_Y.dampingRatio, 1e-4f)
        assertEquals(0.15f, ColorOsSpring.MORPH_EXPAND_PROGRESS.bounce, 1e-4f)
        assertEquals(0.35f, ColorOsSpring.MORPH_EXPAND_PROGRESS.response, 1e-4f)
        assertEquals(322.27f, ColorOsSpring.MORPH_EXPAND_PROGRESS.stiffness, 0.05f)
        assertEquals(0.85f, ColorOsSpring.MORPH_EXPAND_PROGRESS.dampingRatio, 1e-4f)
        assertEquals(0.12f, ColorOsSpring.MORPH_COLLAPSE_PROGRESS.bounce, 1e-4f)
        assertEquals(0.35f, ColorOsSpring.MORPH_COLLAPSE_PROGRESS.response, 1e-4f)
        assertEquals(322.27f, ColorOsSpring.MORPH_COLLAPSE_PROGRESS.stiffness, 0.05f)
        assertEquals(0.88f, ColorOsSpring.MORPH_COLLAPSE_PROGRESS.dampingRatio, 1e-4f)
        assertEquals(0.00f, ColorOsSpring.DRAG_SCRUB_FOLLOW.bounce, 1e-4f)
        assertEquals(0.16f, ColorOsSpring.DRAG_SCRUB_FOLLOW.response, 1e-4f)

        for (spec in listOf(
            ColorOsSpring.MORPH_WIDTH,
            ColorOsSpring.MORPH_HEIGHT,
            ColorOsSpring.MORPH_CORNER,
            ColorOsSpring.MORPH_TRANSLATION_Y,
            ColorOsSpring.MORPH_EXPAND_PROGRESS,
            ColorOsSpring.MORPH_COLLAPSE_PROGRESS,
            ColorOsSpring.DRAG_SCRUB_FOLLOW
        )) {
            val s = Spring1D(0f, spec, valueThreshold = 0.002f).apply { setTarget(1f) }
            val steps = runUntilSettled(s, maxSteps = 480)
            assertTrue("morph preset $spec must converge cleanly (steps=$steps)", steps > 0)
            assertEquals(1f, s.value, 0f)
        }
    }

    @Test
    fun sinkingCardSpec_interpolatesDirectionsAndHandlesSingleCard() {
        // Single card must never divide by zero
        val singleExpand = ColorOsSpring.sinkingCardSpec(index = 0, totalCount = 1, collapsing = false)
        assertEquals(0.16f, singleExpand.bounce, 1e-4f)
        assertEquals(0.35f, singleExpand.response, 1e-4f)
        assertTrue(singleExpand.stiffness.isFinite())

        val singleCollapse = ColorOsSpring.sinkingCardSpec(index = 0, totalCount = 1, collapsing = true)
        assertEquals(0.15f, singleCollapse.bounce, 1e-4f)
        assertEquals(0.35f, singleCollapse.response, 1e-4f)
        assertTrue(singleCollapse.stiffness.isFinite())

        // Expand (Pill -> Stack): top -> bottom, (0.16, 0.35) -> (0.16, 0.45)
        val expFirst = ColorOsSpring.sinkingCardSpec(0, 5, collapsing = false)
        val expMid = ColorOsSpring.sinkingCardSpec(2, 5, collapsing = false)
        val expLast = ColorOsSpring.sinkingCardSpec(4, 5, collapsing = false)
        assertEquals(0.16f, expFirst.bounce, 1e-4f)
        assertEquals(0.35f, expFirst.response, 1e-4f)
        assertEquals(0.16f, expMid.bounce, 1e-4f)
        assertEquals(0.40f, expMid.response, 1e-4f)
        assertEquals(0.16f, expLast.bounce, 1e-4f)
        assertEquals(0.45f, expLast.response, 1e-4f)

        // Collapse (Stack -> Pill): bottom -> top, (0.15, 0.35) -> (0.25, 0.45)
        val colBottom = ColorOsSpring.sinkingCardSpec(4, 5, collapsing = true)
        val colMid = ColorOsSpring.sinkingCardSpec(2, 5, collapsing = true)
        val colTop = ColorOsSpring.sinkingCardSpec(0, 5, collapsing = true)
        assertEquals(0.15f, colBottom.bounce, 1e-4f)
        assertEquals(0.35f, colBottom.response, 1e-4f)
        assertEquals(0.20f, colMid.bounce, 1e-4f)
        assertEquals(0.40f, colMid.response, 1e-4f)
        assertEquals(0.25f, colTop.bounce, 1e-4f)
        assertEquals(0.45f, colTop.response, 1e-4f)

        // Every generated spec must settle cleanly with zero NaN
        for (collapsing in booleanArrayOf(false, true)) {
            for (idx in 0 until 5) {
                val spec = ColorOsSpring.sinkingCardSpec(idx, 5, collapsing)
                val spring = Spring1D(if (collapsing) 1f else 0f, spec, valueThreshold = 0.002f).apply {
                    setTarget(if (collapsing) 0f else 1f)
                }
                val steps = runUntilSettled(spring, maxSteps = 480)
                assertTrue("sinkingCardSpec(idx=$idx, collapsing=$collapsing) failed to settle", steps > 0)
            }
        }
    }

    @Test
    fun pillStackMorphController_twoWayMidAirReversalIsContinuousAndConverges() {
        val noopListener = object : PillStackMorphController.Listener {
            override fun onCommitCollapseBackend() = Unit
            override fun onSettledToPill() = Unit
            override fun onSettledToStack() = Unit
            override fun onRequestUpdateClipping(outerRow: View) = Unit
            override fun onMorphStateChanged(active: Boolean, state: PillStackMorphController.MorphState) = Unit
        }
        val controller = PillStackMorphController(noopListener, timeProviderNs = { 0L }).also { it.placement = V301_PLACEMENT }
        val density = 3.0f
        val pill = MorphBounds(left = 336f, top = 2068f, right = 864f, bottom = 2224f)
        val anchor = MorphBounds(left = 42f, top = 760f, right = 1158f, bottom = 1120f)
        controller.configureGeometry(
            pill = pill,
            anchor = anchor,
            pillCorner = 78f,
            anchorCorner = 72f,
            cardCount = 6,
            initialProgress = 0f,
            density = density
        )
        val expectedShell = controller.shellTargetBounds
        assertEquals(anchor.width, expectedShell.width, 1e-3f)
        assertEquals(anchor.height, expectedShell.height, 1e-3f)
        assertEquals(pill.centerY - PillStackMorphController.computeCardMorphSinkY(0, 0f, density),
            expectedShell.centerY, 1e-3f)

        // Phase 1: Expand 0 -> 1 until mid-flight (~0.45)
        controller.animateToStack(initialVelocityProgress = 0f)
        var reachedMid = false
        for (step in 1..120) {
            controller.stepPhysics(dt120Hz)
            assertTrue("morphProgress finite", controller.morphProgress.isFinite())
            if (controller.morphProgress >= 0.45f) {
                reachedMid = true
                break
            }
        }
        assertTrue("must reach mid-flight >= 0.45", reachedMid)

        val snapP1 = controller.progressSpring.value
        val snapW1 = controller.morphWidthSpring.value
        val snapH1 = controller.morphHeightSpring.value
        val snapC1 = controller.morphCornerSpring.value
        val snapY1 = controller.morphYSpring.value
        val snapCards1 = FloatArray(6) { controller.cardSprings[it].value }

        val velocity = controller.progressSpring.velocity
        val cardVelocity = controller.cardSprings[0].velocity
        controller.animateToPill(initialVelocityProgress = -2.5f)
        assertEquals(velocity, controller.progressSpring.velocity, 0f)
        assertEquals(cardVelocity, controller.cardSprings[0].velocity, 0f)
        assertEquals("progress must stay continuous on reversal", snapP1, controller.progressSpring.value, 0f)
        assertEquals("width must stay continuous on reversal", snapW1, controller.morphWidthSpring.value, 0f)
        assertEquals("height must stay continuous on reversal", snapH1, controller.morphHeightSpring.value, 0f)
        assertEquals("corner must stay continuous on reversal", snapC1, controller.morphCornerSpring.value, 0f)
        assertEquals("y must stay continuous on reversal", snapY1, controller.morphYSpring.value, 0f)
        for (i in 0 until 6) {
            assertEquals("card $i must stay continuous", snapCards1[i], controller.cardSprings[i].value, 0f)
        }

        // Step a few frames while moving back toward 0
        repeat(8) {
            controller.stepPhysics(dt120Hz)
            assertTrue(controller.progressSpring.value.isFinite())
            assertTrue(controller.morphWidthSpring.value.isFinite())
            assertTrue(controller.morphYSpring.value.isFinite())
        }
        val snapP2 = controller.progressSpring.value
        assertTrue("should move back down toward 0 (snapP2=$snapP2 < snapP1=$snapP1)", snapP2 < snapP1)

        // Phase 3: Reverse AGAIN back toward Stack (1) and run to convergence
        controller.animateToStack(initialVelocityProgress = 3.0f)
        assertEquals(snapP2, controller.progressSpring.value, 0f)
        var settledToStack = false
        for (step in 1..480) {
            val moving = controller.stepPhysics(dt120Hz)
            assertTrue(controller.progressSpring.value.isFinite())
            assertTrue(controller.morphWidthSpring.value.isFinite())
            assertTrue(controller.morphHeightSpring.value.isFinite())
            assertTrue(controller.morphCornerSpring.value.isFinite())
            assertTrue(controller.morphYSpring.value.isFinite())
            for (i in 0 until 6) {
                assertTrue(controller.cardSprings[i].value.isFinite())
            }
            if (!moving) {
                settledToStack = true
                break
            }
        }
        assertTrue("reversed morph must settle cleanly", settledToStack)
        assertEquals(1f, controller.progressSpring.value, 0f)
        assertEquals(expectedShell.width, controller.morphWidthSpring.value, 0f)
        assertEquals(expectedShell.height, controller.morphHeightSpring.value, 0f)
        assertEquals(72f, controller.morphCornerSpring.value, 0f)
        assertEquals(expectedShell.centerY, controller.morphYSpring.value, 0f)
        for (i in 0 until 6) {
            assertEquals(1f, controller.cardSprings[i].value, 0f)
        }
    }

    @Test
    fun morphCardCurves_matchSpecBoundsAndCrossfade() {
        // Collapse card alpha: 0 at <= 0.35, 1 at >= 0.90, linear ramp over 0.55
        assertEquals(0f, PillStackMorphController.computeCardMorphAlpha(0f, collapsing = true), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeCardMorphAlpha(0.35f, collapsing = true), 1e-4f)
        assertEquals(0.5f, PillStackMorphController.computeCardMorphAlpha(0.625f, collapsing = true), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeCardMorphAlpha(0.90f, collapsing = true), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeCardMorphAlpha(1f, collapsing = true), 1e-4f)

        // Collapse shell alpha: 0 at >= 0.92, 1 at <= 0.62 (ease-out quad)
        assertEquals(1f, PillStackMorphController.computeShellAlpha(0f, collapsing = true), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeShellAlpha(0.62f, collapsing = true), 1e-4f)
        assertEquals(0.75f, PillStackMorphController.computeShellAlpha(0.77f, collapsing = true), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeShellAlpha(0.92f, collapsing = true), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeShellAlpha(1f, collapsing = true), 1e-4f)

        // Live content reaches full opacity before input handoff.
        assertEquals(1f, PillStackMorphController.computeContentAlpha(0f, collapsing = true), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeContentAlpha(0.08f, collapsing = true), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeContentAlpha(0.45f, collapsing = true), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeContentAlpha(0.12f, true), 1e-4f)
        assertEquals(0.5f, PillStackMorphController.computeContentAlpha(0.285f, true), 1e-4f)

        // Expand content alpha: 1 at 0, 0 at >= 0.28
        assertEquals(1f, PillStackMorphController.computeContentAlpha(0f, collapsing = false), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeContentAlpha(0.28f, collapsing = false), 1e-4f)

        // Expand shell alpha: 1 at <= 0.55, 0 at >= 0.90
        assertEquals(1f, PillStackMorphController.computeShellAlpha(0f, collapsing = false), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeShellAlpha(0.55f, collapsing = false), 1e-4f)
        assertEquals(0.5f, PillStackMorphController.computeShellAlpha(0.725f, collapsing = false), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeShellAlpha(0.90f, collapsing = false), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeShellAlpha(1f, collapsing = false), 1e-4f)

        // Expand card alpha: 0 at <= 0.25, 1 at >= 0.75
        assertEquals(0f, PillStackMorphController.computeCardMorphAlpha(0f, collapsing = false), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeCardMorphAlpha(0.25f, collapsing = false), 1e-4f)
        assertEquals(0.5f, PillStackMorphController.computeCardMorphAlpha(0.50f, collapsing = false), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeCardMorphAlpha(0.75f, collapsing = false), 1e-4f)
        assertEquals(1f, PillStackMorphController.computeCardMorphAlpha(1f, collapsing = false), 1e-4f)

        // Independent scaleX (0.82 -> 1.0) & scaleY (0.86 -> 1.0) clamped safely on overshoot
        assertEquals(0.82f, PillStackMorphController.computeCardMorphScaleX(0f), 1e-4f)
        assertEquals(1.00f, PillStackMorphController.computeCardMorphScaleX(1f), 1e-4f)
        assertEquals(0.86f, PillStackMorphController.computeCardMorphScaleY(0f), 1e-4f)
        assertEquals(1.00f, PillStackMorphController.computeCardMorphScaleY(1f), 1e-4f)
        assertTrue(PillStackMorphController.computeCardMorphScaleX(-0.5f) >= 0.80f)
        assertTrue(PillStackMorphController.computeCardMorphScaleY(-0.5f) >= 0.84f)

        // Deep Full-Travel SinkY: (1 - p) * (170dp + index * 10dp)
        val density = 3.0f
        assertEquals(170f * density, PillStackMorphController.computeCardMorphSinkY(0, 0f, density), 1e-3f)
        assertEquals(180f * density, PillStackMorphController.computeCardMorphSinkY(1, 0f, density), 1e-3f)
        assertEquals(200f * density, PillStackMorphController.computeCardMorphSinkY(3, 0f, density), 1e-3f)
        assertEquals(85f * density, PillStackMorphController.computeCardMorphSinkY(0, 0.5f, density), 1e-3f)
        assertEquals(0f, PillStackMorphController.computeCardMorphSinkY(0, 1f, density), 1e-4f)
        assertEquals(0f, PillStackMorphController.computeCardMorphSinkY(5, 1f, density), 1e-4f)
    }

    @Test
    fun uniformSink_neverProducesNegativeGapOrCardCollisionAcrossProgress() {
        val cardHeights = floatArrayOf(348f, 240f, 210f, 220f, 200f, 190f)
        val densities = floatArrayOf(2.0f, 3.0f, 3.5f)
        val restingGaps = floatArrayOf(24f, 0f)

        for (density in densities) {
            for (restingGap in restingGaps) {
                val baseTops = FloatArray(cardHeights.size)
                var cursor = 750f
                for (i in cardHeights.indices) {
                    baseTops[i] = cursor
                    cursor += cardHeights[i] + restingGap
                }
                for (step in 0..1000) {
                    val p = step / 1000f
                    for (i in 0 until cardHeights.size - 1) {
                        val bottomI = baseTops[i] + cardHeights[i] + PillStackMorphController.computeCardMorphSinkY(i, p, density)
                        val topNext = baseTops[i + 1] + PillStackMorphController.computeCardMorphSinkY(i + 1, p, density)
                        val gap = topNext - bottomI
                        assertTrue(
                            "collision detected at density=$density restingGap=$restingGap p=$p pair=($i,${i + 1}) gap=$gap",
                            gap >= restingGap - 1e-4f
                        )
                    }
                }
            }
        }

        // Dynamic 120Hz sinkingCardSpec verification for both Expand (0 -> 1) and Collapse (1 -> 0)
        val density = 3.0f
        val count = 5
        val baseTops = FloatArray(count)
        var cursor = 750f
        for (i in 0 until count) {
            baseTops[i] = cursor
            cursor += cardHeights[i] + 24f
        }
        for (collapsing in booleanArrayOf(false, true)) {
            val startP = if (collapsing) 1f else 0f
            val targetP = if (collapsing) 0f else 1f
            val springs = Array(count) { idx ->
                Spring1D(startP, ColorOsSpring.sinkingCardSpec(idx, count, collapsing), valueThreshold = 0.002f).apply {
                    setTarget(targetP)
                }
            }
            for (frame in 1..240) {
                var anyMoving = false
                for (i in 0 until count) {
                    if (springs[i].step(dt120Hz)) anyMoving = true
                }
                for (i in 0 until count - 1) {
                    val bottomI = baseTops[i] + cardHeights[i] +
                        PillStackMorphController.computeCardMorphSinkY(i, springs[i].value, density)
                    val topNext = baseTops[i + 1] +
                        PillStackMorphController.computeCardMorphSinkY(i + 1, springs[i + 1].value, density)
                    val gap = topNext - bottomI
                    assertTrue(
                        "dynamic collision collapsing=$collapsing frame=$frame pair=($i,${i + 1}) gap=$gap",
                        gap >= -1e-3f
                    )
                }
                if (!anyMoving) break
            }
        }
    }

    @Test
    fun morphCurves_guaranteeContinuousPresenceAbove75Percent() {
        var minCollapsePresence = 1f
        var minExpandPresence = 1f
        for (step in 0..1000) {
            val p = step / 1000f

            val colCard = PillStackMorphController.computeCardMorphAlpha(p, collapsing = true)
            val colShell = PillStackMorphController.computeShellAlpha(p, collapsing = true)
            val colPresence = maxOf(colCard, colShell)
            if (colPresence < minCollapsePresence) minCollapsePresence = colPresence
            assertTrue(
                "collapse presence dropped below 0.75 at p=$p: card=$colCard shell=$colShell",
                colPresence >= 0.75f
            )
            if (p <= 0.35f) {
                assertEquals("collapse cardAlpha must be 0 at p=$p", 0f, colCard, 0f)
            }
            if (p <= 0.62f) {
                assertEquals("collapse shellAlpha must stay 1.0 during flight at p=$p", 1f, colShell, 0f)
            }

            val expCard = PillStackMorphController.computeCardMorphAlpha(p, collapsing = false)
            val expShell = PillStackMorphController.computeShellAlpha(p, collapsing = false)
            val expPresence = maxOf(expCard, expShell)
            if (expPresence < minExpandPresence) minExpandPresence = expPresence
            assertTrue(
                "expand presence dropped below 0.75 at p=$p: card=$expCard shell=$expShell",
                expPresence >= 0.75f
            )
            if (p <= 0.25f) {
                assertEquals("expand cardAlpha must be 0 at p=$p", 0f, expCard, 0f)
            }
            if (p >= 0.90f) {
                assertEquals("expand shellAlpha must be 0 at p=$p", 0f, expShell, 1e-5f)
            }
        }
        assertTrue("minCollapsePresence=$minCollapsePresence >= 0.75", minCollapsePresence >= 0.75f)
        assertTrue("minExpandPresence=$minExpandPresence >= 0.75", minExpandPresence >= 0.75f)
    }

    @Test
    fun commitCollapseBackend_firesOnlyAtOrBelowHandoffProgress() {
        assertEquals(0.12f, PillStackMorphController.NEAR_PILL_COMMIT_PROGRESS, 0f)
        var commitCount = 0
        val listener = object : PillStackMorphController.Listener {
            override fun onCommitCollapseBackend() {
                commitCount++
            }
            override fun onSettledToPill() = Unit
            override fun onSettledToStack() = Unit
            override fun onRequestUpdateClipping(outerRow: View) = Unit
            override fun onMorphStateChanged(active: Boolean, state: PillStackMorphController.MorphState) = Unit
        }
        val controller = PillStackMorphController(listener, timeProviderNs = { 0L }).also { it.placement = V301_PLACEMENT }
        val pill = MorphBounds(left = 336f, top = 2068f, right = 864f, bottom = 2224f)
        val anchor = MorphBounds(left = 42f, top = 760f, right = 1158f, bottom = 1120f)

        // Above handoff threshold (p = 0.50 > 0.12): must defer backend commit
        controller.configureGeometry(pill, anchor, 78f, 72f, cardCount = 3, initialProgress = 0.50f, density = 3.0f)
        controller.commitCollapseToPill(vyPxPerSec = 1000f)
        assertEquals("must defer commit while p > 0.12", 0, commitCount)

        controller.configureGeometry(pill, anchor, 78f, 72f, cardCount = 3, initialProgress = 1.0f, density = 3.0f)
        controller.animateToPill(initialVelocityProgress = -1.5f)
        assertEquals("must remain deferred while starting collapse at p=1.0", 0, commitCount)
        var guard = 0
        while (controller.morphProgress > PillStackMorphController.NEAR_PILL_COMMIT_PROGRESS && guard < 240) {
            controller.stepPhysics(dt120Hz)
            guard++
        }
        assertTrue(
            "expected morphProgress <= 0.12 (was ${controller.morphProgress})",
            controller.morphProgress <= PillStackMorphController.NEAR_PILL_COMMIT_PROGRESS
        )
        controller.commitCollapseToPill(vyPxPerSec = 1000f)
        assertEquals("must commit immediately once active morph reaches p <= 0.12", 1, commitCount)
    }

    @Test
    fun liveCapsuleGeometry_limitsTravelAndNeverExceedsMaxBottom() {
        val noopListener = object : PillStackMorphController.Listener {
            override fun onCommitCollapseBackend() = Unit
            override fun onSettledToPill() = Unit
            override fun onSettledToStack() = Unit
            override fun onRequestUpdateClipping(outerRow: View) = Unit
            override fun onMorphStateChanged(active: Boolean, state: PillStackMorphController.MorphState) = Unit
        }
        val controller = PillStackMorphController(noopListener, timeProviderNs = { 0L }).also { it.placement = V301_PLACEMENT }
        val pill = MorphBounds(left = 336f, top = 2068f, right = 864f, bottom = 2224f)
        val anchor = MorphBounds(left = 42f, top = 760f, right = 1158f, bottom = 1120f)
        val screenWidthPx = 1200
        val out = MorphBounds()

        // Collapse 1 -> 0 with aggressive downward fling velocity to stress morphYSpring bounce
        controller.configureGeometry(pill, anchor, 78f, 72f, cardCount = 4, initialProgress = 1f, density = 3.0f)
        assertEquals(PillStackMorphController.computeCardMorphSinkY(0, 0f, 3f),
            pill.centerY - controller.shellTargetBounds.centerY, 1e-4f)
        controller.animateToPill(initialVelocityProgress = -6.0f)
        var prevBottom = out.bottom
        var minSeenTop = Float.MAX_VALUE
        var maxSeenBottom = Float.MIN_VALUE
        for (step in 0..480) {
            if (step > 0) {
                val moving = controller.stepPhysics(dt120Hz)
                if (!moving) {
                    PillStackMorphController.computeCapsuleRect(
                        widthPx = controller.morphWidthSpring.value,
                        heightPx = controller.morphHeightSpring.value,
                        centerYPx = controller.morphYSpring.value,
                        cornerPx = controller.morphCornerSpring.value,
                        pillBounds = controller.pillBounds,
                        anchorBounds = controller.shellTargetBounds,
                        progress = controller.morphProgress,
                        screenWidthPx = screenWidthPx,
                        placement = V301_PLACEMENT,
                        outBounds = out
                    )
                    prevBottom = out.bottom
                    if (out.top < minSeenTop) minSeenTop = out.top
                    if (out.bottom > maxSeenBottom) maxSeenBottom = out.bottom
                    break
                }
            }
            val corner = PillStackMorphController.computeCapsuleRect(
                widthPx = controller.morphWidthSpring.value,
                heightPx = controller.morphHeightSpring.value,
                centerYPx = controller.morphYSpring.value,
                cornerPx = controller.morphCornerSpring.value,
                pillBounds = controller.pillBounds,
                anchorBounds = controller.shellTargetBounds,
                progress = controller.morphProgress,
                screenWidthPx = screenWidthPx,
                placement = V301_PLACEMENT,
                outBounds = out
            )
            assertTrue("collapse frame $step left/top/right/bottom finite", out.left.isFinite() && out.top.isFinite() && out.right.isFinite() && out.bottom.isFinite())
            assertTrue("collapse frame $step corner finite and >= 0", corner.isFinite() && corner >= 0f)
            assertTrue(
                "collapse frame $step bottom=${out.bottom} exceeded MAX_PILL_SCREEN_BOTTOM",
                out.bottom <= V301_PLACEMENT.maxBottomPx + 1e-3f
            )
            if (out.top < minSeenTop) minSeenTop = out.top
            if (out.bottom > maxSeenBottom) maxSeenBottom = out.bottom
            prevBottom = out.bottom
        }
        assertTrue("travel must be bounded by the first row sink", minSeenTop >=
            controller.shellTargetBounds.centerY - anchor.height * 1.25f / 2f - 1e-3f)
        assertTrue("collapse must land at pill bottom ($maxSeenBottom)", maxSeenBottom >= 2200f)
        assertEquals(pill.bottom, prevBottom, 0.5f)
        assertEquals(pill.left, out.left, 0.5f)
        assertEquals(pill.right, out.right, 0.5f)

        // Expand 0 -> 1 back to full anchor rect
        controller.configureGeometry(pill, anchor, 78f, 72f, cardCount = 4, initialProgress = 0f, density = 3.0f)
        controller.animateToStack(initialVelocityProgress = 3.5f)
        for (step in 1..480) {
            val moving = controller.stepPhysics(dt120Hz)
            val corner = PillStackMorphController.computeCapsuleRect(
                widthPx = controller.morphWidthSpring.value,
                heightPx = controller.morphHeightSpring.value,
                centerYPx = controller.morphYSpring.value,
                cornerPx = controller.morphCornerSpring.value,
                pillBounds = controller.pillBounds,
                anchorBounds = controller.shellTargetBounds,
                progress = controller.morphProgress,
                screenWidthPx = screenWidthPx,
                placement = V301_PLACEMENT,
                outBounds = out
            )
            assertTrue("expand frame $step finite", out.left.isFinite() && out.top.isFinite() && out.right.isFinite() && out.bottom.isFinite() && corner.isFinite())
            assertTrue(
                "expand frame $step bottom=${out.bottom} exceeded MAX_PILL_SCREEN_BOTTOM",
                out.bottom <= V301_PLACEMENT.maxBottomPx + 1e-3f
            )
            if (!moving) break
        }
        assertEquals(anchor.left, out.left, 0.5f)
        assertEquals(controller.shellTargetBounds.top, out.top, 0.5f)
        assertEquals(anchor.right, out.right, 0.5f)
        assertEquals(controller.shellTargetBounds.bottom, out.bottom, 0.5f)
    }

    @Test
    fun morphClockNotifY_interpolatesContinuouslyBetweenStretchedAndShrunk() {
        val stretchedY = 2088f
        val shrunkMinY = 749f
        assertEquals(stretchedY, PillStackMorphController.computeMorphClockNotifY(stretchedY, shrunkMinY, 0f), 1e-4f)
        assertEquals(shrunkMinY, PillStackMorphController.computeMorphClockNotifY(stretchedY, shrunkMinY, 1f), 1e-4f)
        assertEquals(1418.5f, PillStackMorphController.computeMorphClockNotifY(stretchedY, shrunkMinY, 0.5f), 1e-3f)
        assertEquals(stretchedY, PillStackMorphController.computeMorphClockNotifY(stretchedY, shrunkMinY, -0.5f), 1e-4f)
        assertEquals(shrunkMinY, PillStackMorphController.computeMorphClockNotifY(stretchedY, shrunkMinY, 1.5f), 1e-4f)
        // Preserve both real endpoints even if HyperOS places the stack below the Pill.
        assertEquals(2068f, PillStackMorphController.computeMorphClockNotifY(2068f, 2100f, 0f), 1e-4f)
        assertEquals(2084f, PillStackMorphController.computeMorphClockNotifY(2068f, 2100f, 0.5f), 1e-4f)
        assertEquals(2100f, PillStackMorphController.computeMorphClockNotifY(2068f, 2100f, 1f), 1e-4f)
    }

    @Test
    fun scrubState_keepsFrameLoopAliveWhenFingerHeldStillAndNotifiesStateTransitions() {
        var nowNs = 1_000_000_000L
        val transitions = ArrayList<PillStackMorphController.MorphState>()
        val progressEvents = ArrayList<Float>()
        val listener = object : PillStackMorphController.Listener {
            override fun onCommitCollapseBackend() = Unit
            override fun onSettledToPill() = Unit
            override fun onSettledToStack() = Unit
            override fun onRequestUpdateClipping(outerRow: View) = Unit
            override fun onMorphStateChanged(active: Boolean, state: PillStackMorphController.MorphState) {
                transitions.add(state)
            }
            override fun onMorphProgressChanged(progress: Float) {
                progressEvents.add(progress)
            }
        }
        var scheduledRunnable: Runnable? = null
        var scheduleCount = 0
        val host = object : MorphShellHost {
            override val capsuleHeightPx: Int = 135
            override val targetMorphPillWidthPx: Int = 528
            override fun applyCapsuleMorph(
                offsetX: Float,
                offsetY: Float,
                widthPx: Float,
                heightPx: Float,
                cornerRadiusPx: Float,
                shellAlpha: Float,
                contentAlpha: Float
            ) = Unit
            override fun clearMorphVisualState(settledVisible: Boolean) = Unit
            override fun scheduleMorphFrame(runnable: Runnable) {
                scheduledRunnable = runnable
                scheduleCount++
            }
            override fun cancelMorphFrame(runnable: Runnable) {
                if (scheduledRunnable === runnable) {
                    scheduledRunnable = null
                }
            }
        }

        val controller = PillStackMorphController(listener, timeProviderNs = { nowNs }).also { it.placement = V301_PLACEMENT }
        controller.beginStackScrub(
            host = host,
            cards = emptyList(),
            nsslScreenTop = 749f,
            screenWidthPx = 1200,
            density = 3.0f,
            shrunkMinY = 749f,
            nsslView = null
        )
        assertEquals(PillStackMorphController.MorphState.SCRUBBING_FROM_STACK, controller.state)
        assertEquals(listOf(PillStackMorphController.MorphState.SCRUBBING_FROM_STACK), transitions)
        assertTrue("beginStackScrub must emit initial progress", progressEvents.isNotEmpty())
        assertEquals(1f, progressEvents.last(), 1e-4f)
        assertTrue("progressSpring starts settled at 1f", controller.progressSpring.isSettled)
        assertEquals(1, scheduleCount)

        // Hold finger completely motionless for 5 frames: loop MUST stay scheduled
        repeat(5) {
            val next = scheduledRunnable
            assertTrue("frame loop stopped unexpectedly during SCRUBBING_FROM_STACK", next != null)
            scheduledRunnable = null
            nowNs += 8_333_333L
            next!!.run()
        }
        assertEquals(6, scheduleCount)
        assertTrue("onMorphProgressChanged should fire during scrub ticks", progressEvents.size >= 6)

        // Commit collapse transitions SCRUBBING_FROM_STACK -> SETTLING_TO_PILL -> IDLE_PILL
        controller.commitCollapseToPill(vyPxPerSec = 1500f)
        assertEquals(PillStackMorphController.MorphState.SETTLING_TO_PILL, controller.state)
        assertTrue(transitions.contains(PillStackMorphController.MorphState.SETTLING_TO_PILL))

        var guard = 0
        while (scheduledRunnable != null && guard < 360) {
            val next = scheduledRunnable!!
            scheduledRunnable = null
            nowNs += 8_333_333L
            next.run()
            guard++
        }
        assertEquals(PillStackMorphController.MorphState.IDLE_PILL, controller.state)
        assertEquals(PillStackMorphController.MorphState.IDLE_PILL, transitions.last())
        assertEquals(0f, controller.currentProgress, 1e-4f)
    }
}
