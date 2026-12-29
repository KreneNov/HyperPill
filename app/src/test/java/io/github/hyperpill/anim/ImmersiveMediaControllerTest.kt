package io.github.hyperpill.anim

import android.view.Display
import io.github.hyperpill.anim.ImmersiveMediaController.State
import io.github.hyperpill.config.HyperPillConfig
import io.github.hyperpill.model.DeviceScreenMetrics
import io.github.hyperpill.model.PillConstants
import io.github.hyperpill.model.PillPlacementMode
import io.github.hyperpill.model.PillPlacementResolver
import io.github.hyperpill.model.PlacementRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class ImmersiveMediaControllerTest {
    private val dt = 1f / 120f
    private val devices = listOf(
        DeviceScreenMetrics.XIAOMI_14,
        DeviceScreenMetrics(1440, 3200, 3.5f, PlacementRect(605, 2350, 835, 2580)),
        DeviceScreenMetrics(1080, 2400, 2.75f, fodRect = null)
    )

    @Test fun immersiveDefaultsOnAndRemainsIndependentOfGlassAndAod() {
        val config = HyperPillConfig.DEFAULT
        assertTrue(config.immersiveMediaEnabled)
        assertTrue(config.copy(liquidGlassEnabled = false, showOnFullAod = false).sanitized().immersiveMediaEnabled)
        assertFalse(config.copy(immersiveMediaEnabled = false).sanitized().immersiveMediaEnabled)
    }

    @Test fun allPresetsConvergeAndRetargetWithoutLosingVelocity() {
        val presets = listOf(
            ColorOsSpring.IMMER_ENTER_PROGRESS to SpringSpec(0.16f, 0.42f),
            ColorOsSpring.IMMER_EXIT_PROGRESS to SpringSpec(0.10f, 0.36f),
            ColorOsSpring.IMMER_ART_HERO to SpringSpec(0.22f, 0.44f),
            ColorOsSpring.IMMER_ART_PLAY_SCALE to SpringSpec(0.24f, 0.36f),
            ColorOsSpring.IMMER_SCRUB_FOLLOW to SpringSpec(0f, 0.14f)
        )
        for ((preset, expected) in presets) {
            assertEquals(expected, preset)
            val spring = Spring1D(0f, preset)
            spring.setTarget(1f)
            repeat(8) { spring.step(dt) }
            val x = spring.value
            val v = spring.velocity
            assertTrue(x > 0f && x < 1f && v > 0f)
            spring.setTarget(0f, preset)
            assertEquals(x, spring.value, 0f)
            assertEquals(v, spring.velocity, 0f)
            repeat(120) {
                spring.step(dt)
                assertTrue(spring.value.isFinite() && spring.velocity.isFinite())
            }
            assertTrue(spring.isSettled)
            assertEquals(0f, spring.value, 0f)
            assertEquals(0f, spring.velocity, 0f)
        }
    }

    @Test fun bothFlightDirectionsAreInterruptible() {
        val c = ImmersiveMediaController(3f)
        for (frame in 1..36) {
            c.dismissImmediately()
            c.expand()
            repeat(frame) { c.step(dt) }
            val x = c.progress
            val v = c.velocity
            val art = c.artProgress
            val artV = c.artVelocity
            c.collapse()
            assertEquals(x, c.progress, 0f)
            assertEquals(v, c.velocity, 0f)
            assertEquals(art, c.artProgress, 0f)
            assertEquals(artV, c.artVelocity, 0f)
            repeat(9) { c.step(dt) }
            val back = c.progress
            val speed = c.velocity
            c.expand()
            assertEquals(back, c.progress, 0f)
            assertEquals(speed, c.velocity, 0f)
            repeat(120) { c.step(dt) }
            assertEquals(State.SHOWN, c.state)
            assertEquals(1f, c.progress, 0f)
        }
        c.setPlaying(false)
        repeat(120) { c.step(dt) }
        assertEquals(0.86f, c.playScale, 0f)
        c.setPlaying(true)
        repeat(120) { c.step(dt) }
        assertEquals(1f, c.playScale, 0f)
    }

    @Test fun safeControlsAndContinuousHeroAcrossLowHighAndSideSensors() {
        for ((index, m) in devices.withIndex()) {
            val d = m.density
            val r = PillPlacementResolver.resolve(m, (45 * d).roundToInt(), (152 * d).roundToInt(), 0f)
            val expected = listOf(PillPlacementMode.ABOVE_FOD, PillPlacementMode.BELOW_FOD, PillPlacementMode.AUTO)
            assertEquals(expected[index], r.resolvedMode)
            val cx = m.screenWidthPx / 2f
            val f = r.safeFodExclusionRect
            val pill = MediaBox(cx - 85 * d, r.targetBottomPx - 45 * d, cx + 85 * d, r.targetBottomPx)
            val icon = MediaBox(pill.left + 6.5f * d, pill.cy - 16 * d, pill.left + 38.5f * d, pill.cy + 16 * d)
            val layout = ImmersiveLayoutSpec(m.screenWidthPx, m.screenHeightPx, d, pill, icon, f)
            val boxes = listOf(layout.clock, layout.heroArtRect, layout.text, layout.seek, layout.controls)
            for (b in boxes) {
                assertTrue(b.width > 0 && b.height > 0)
                assertTrue(b.left >= 0 && b.right <= m.screenWidthPx && b.top >= 0)
                assertTrue(b.bottom <= m.screenHeightPx - 109f * d)
                assertTrue(f.isEmpty || b.bottom <= f.top - 24f * d)
                assertFalse(layout.passesThrough(b.cx, b.cy))
            }
            boxes.zipWithNext().forEach { (a, b) -> assertTrue(a.bottom <= b.top) }
            if (!f.isEmpty) assertTrue(layout.passesThrough(f.left.toFloat(), f.top.toFloat()))
            assertTrue(layout.passesThrough(0f, m.screenHeightPx - 50f * d))
            val frame = HeroFrame()
            layout.interpolateHero(frame, 0f, 0.85f)
            assertEquals(icon.left, frame.left, 0.01f)
            assertEquals(icon.top, frame.top, 0.01f)
            assertEquals(icon.width, frame.size, 0.01f)
            assertEquals(8f * d, frame.cornerRadius, 0.01f)
            for (step in 0..1000) {
                val lastTop = frame.top
                layout.interpolateHero(frame, step / 1000f, 1f)
                assertTrue(kotlin.math.abs(lastTop - frame.top) < 4f * d)
                assertTrue(frame.left >= 0 && frame.left + frame.size <= m.screenWidthPx)
                assertTrue(frame.top >= 0 && frame.top + frame.size <= m.screenHeightPx)
                assertFalse("FOD collision at step $step on $m", !f.isEmpty &&
                    frame.left < f.right && frame.left + frame.size > f.left &&
                    frame.top < f.bottom && frame.top + frame.size > f.top)
            }
            assertEquals(layout.heroArtRect.left, frame.left, 0.01f)
            assertEquals(layout.heroArtRect.top, frame.top, 0.01f)
            assertEquals(layout.heroArtRect.width, frame.size, 0.01f)
            assertEquals(0f, frame.cornerRadius, 0.01f)
        }
    }

    @Test fun dragDirectionAndExactReleaseThresholds() {
        assertFalse(ImmersiveMediaController.startsClose(0f, 8f, 8f))
        assertFalse(ImmersiveMediaController.startsClose(-20f, 27f, 8f))
        assertTrue(ImmersiveMediaController.startsClose(-20f, 27.1f, 8f))
        fun check(dy: Float, vy: Float, cancelled: Boolean, closes: Boolean) {
            val c = ImmersiveMediaController(3f)
            c.expand()
            repeat(120) { c.step(dt) }
            c.scrubClose(dy)
            repeat(12) { c.step(dt) }
            assertEquals(State.SCRUBBING_CLOSE, c.state)
            val x = c.progress
            c.release(dy, vy, cancelled)
            assertEquals(x, c.progress, 0f)
            if (closes) assertEquals(-vy / 600f, c.velocity, 0.001f)
            repeat(120) { c.step(dt) }
            assertEquals(if (closes) State.HIDDEN else State.SHOWN, c.state)
            assertEquals(if (closes) 0f else 1f, c.progress, 0f)
        }
        check(203.99f, 999.99f, false, false)
        check(204f, 0f, false, true)
        check(15f, 1000f, false, true)
        check(420f, 1400f, true, false)
    }

    @Test fun playingCoverSpansTheWholeScreenAndPausedCoverShrinks() {
        for (m in devices) {
            val spec = layoutFor(m)
            val cover = HeroFrame()
            assertEquals(m.screenWidthPx.toFloat(), spec.heroArtRect.width, 0f)
            spec.interpolateHero(cover, 1f, playScale = 1f)
            assertEquals(0f, cover.left, 0.01f)
            assertEquals(m.screenWidthPx.toFloat(), cover.left + cover.size, 0.01f)
            assertEquals(1f, cover.feather, 0f)
            spec.interpolateHero(cover, 1f, playScale = 0.86f)
            assertEquals(0.86f * m.screenWidthPx, cover.size, 0.01f)
            assertEquals(28f * m.density, cover.cornerRadius, 0.01f)
        }
    }

    @Test fun nativeClockNeverTouchesTheFlyingCover() {
        // Date line, shortest and stretched clock as HyperOS reports them on Xiaomi 14.
        val k = devices[0].screenHeightPx / 2670f
        val spec = layoutFor(devices[0])
        val clock = ImmersiveClockTransform()
        val cover = HeroFrame()
        assertTrue(clock.fit(237f * k, 749f * k, spec.clockRegion.top, spec.clockRegion.bottom))
        for (i in 0..100) {
            val p = i / 100f
            clock.update(p)
            spec.interpolateHero(cover, p, 1f)
            val bottom = (1700f + (749f - 1700f) * p) * k * clock.scale + clock.translationY
            assertTrue("$bottom over ${cover.top} at $p", bottom <= cover.top + 0.5f)
        }
        clock.update(1f)
        assertTrue(237f * k * clock.scale + clock.translationY >= spec.clockRegion.top - 0.5f)
    }

    @Test fun nativeClockKeepsItsSizeBehindThePlayer() {
        // Resizing it is visible through the backdrop, which is translucent at both ends of the flight.
        assertFalse(ImmersiveMediaController.holdsNativeClock(active = true, fallingAsleep = false, coversClock = true))
        assertTrue(ImmersiveMediaController.holdsNativeClock(active = true, fallingAsleep = false, coversClock = false))
        assertFalse(ImmersiveMediaController.holdsNativeClock(active = true, fallingAsleep = true, coversClock = false))
        assertFalse(ImmersiveMediaController.holdsNativeClock(active = false, fallingAsleep = false, coversClock = false))
    }

    @Test fun everyLifecycleExitStopsInFlightMotion() {
        val flags = booleanArrayOf(true, true, false, false, false, true, true)
        fun blocked() = ImmersiveMediaController.mustDismiss(
            flags[0], flags[1], flags[2], flags[3], flags[4], flags[5], flags[6]
        )
        assertFalse(blocked())
        for (i in flags.indices) {
            flags[i] = !flags[i]
            assertTrue(blocked())
            val c = ImmersiveMediaController(3f)
            c.expand()
            repeat(10) { c.step(dt) }
            c.scrubClose(120f)
            c.dismissImmediately()
            c.step(dt)
            assertEquals(State.HIDDEN, c.state)
            assertEquals(0f, c.progress, 0f)
            assertEquals(0f, c.artProgress, 0f)
            assertEquals(0f, c.velocity, 0f)
            flags[i] = !flags[i]
        }
    }

    @Test fun forceDismissFromAnyStateCannotBeRevivedByLateRelease() {
        for (state in State.entries) {
            val c = ImmersiveMediaController(3f)
            if (state != State.HIDDEN) c.expand()
            if (state != State.EXPANDING) repeat(120) { c.step(dt) }
            if (state == State.SCRUBBING_CLOSE) c.scrubClose(40f)
            if (state == State.COLLAPSING) c.collapse()
            assertEquals(state, c.state)
            c.dismissImmediately()
            c.release(0f, 0f, cancelled = true)
            repeat(10) { c.step(dt) }
            assertEquals(State.HIDDEN, c.state)
            assertEquals(0f, c.progress, 0f)
            assertEquals(0f, c.artVelocity, 0f)
        }
    }

    @Test fun extrapolatesOnlyFromValidPlaybackClockAndClampsAtTrackEnds() {
        val line = PlaybackTimeline(240000, 20000, 1000, 1.5f, true)
        assertEquals(23000L, line.positionAt(3000L))
        assertEquals(20000L, line.positionAt(900L))
        assertEquals(240000L, line.positionAt(500000L))
        assertEquals(20000L, line.copy(speed = 0f).positionAt(30000L))
        assertEquals(20000L, line.copy(speed = Float.NaN).positionAt(30000L))
        assertEquals(20000L, line.copy(updatedAtMs = 0).positionAt(30000L))
        assertEquals(0L, line.copy(speed = -1f).positionAt(30000L))
        assertEquals(0L, line.copy(durationMs = -1).positionAt(30000L))
    }

    private fun layoutFor(m: DeviceScreenMetrics): ImmersiveLayoutSpec {
        val d = m.density
        val placement = PillPlacementResolver.resolve(m, (45*d).roundToInt(), (152*d).roundToInt(), 0f)
        val cx = m.screenWidthPx / 2f
        val y = placement.targetBottomPx
        val pill = MediaBox(cx - 76*d, y - 45*d, cx + 76*d, y)
        val art = MediaBox(pill.left + 6*d, y - 38*d, pill.left + 38*d, y - 6*d)
        return ImmersiveLayoutSpec(m.screenWidthPx, m.screenHeightPx, d, pill, art, placement.safeFodExclusionRect)
    }

    @Test fun playingCoverReachesBothEdgesOnAllSensorLayouts() {
        for (m in devices) {
            val spec = layoutFor(m)
            assertEquals(0f, spec.heroArtRect.left, 0f)
            assertEquals(m.screenWidthPx.toFloat(), spec.heroArtRect.right, 0f)
        }
    }

    @Test fun pauseAndResumeConvergeToTheNewCoverGeometry() {
        for (m in devices) {
            val spec = layoutFor(m)
            val c = ImmersiveMediaController(m.density)
            val frame = HeroFrame()
            c.expand()
            for (playing in listOf(false, true, false, true)) {
                c.setPlaying(playing)
                repeat(120) {
                    c.step(dt)
                    spec.interpolateHero(frame, c.artProgress, c.playScale)
                    assertTrue(frame.size.isFinite() && frame.cornerRadius.isFinite())
                }
                val scale = if (playing) 1f else 0.86f
                assertEquals(scale, c.playScale, 0f)
                assertEquals(m.screenWidthPx * scale, frame.size, 0.01f)
                assertEquals(if (playing) 1f else 0f, frame.feather, 0f)
                assertFalse(c.moving)
                assertEquals(if (playing) 0f else 28f * m.density, frame.cornerRadius, 0.01f)
            }
        }
    }

    @Test fun cardAndBackdropRespectFodAndBothShortcutsDuringFlight() {
        for (m in devices) {
            val spec = layoutFor(m)
            val d = m.density
            val w = m.screenWidthPx.toFloat()
            val h = m.screenHeightPx.toFloat()
            val fod = spec.safeFodExclusionRect
            val bottom = h - PillPlacementResolver.SHORTCUT_AREA_DP * d
            assertEquals(MediaBox(0f, 0f, w, h), spec.backdropRect)
            val card = spec.controlCardRect
            assertEquals(18*d, card.left, 0.01f)
            assertEquals(w - 18*d, card.right, 0.01f)
            assertTrue(card.bottom <= bottom)
            assertTrue(fod.isEmpty || card.bottom <= fod.top - 18*d)
            assertTrue(spec.passesThrough(1f, bottom))
            assertTrue(spec.passesThrough(w - 1f, h - 1f))
            for (row in listOf(spec.text, spec.seek, spec.controls)) {
                assertTrue(card.contains(row.left, row.top) && card.contains(row.right, row.bottom))
            }
            val frame = CardFrame()
            for (i in 0..1000) {
                spec.interpolateCard(frame, i / 1000f)
                assertFalse(!fod.isEmpty && frame.left < fod.right && frame.right > fod.left &&
                    frame.top < fod.bottom && frame.bottom > fod.top)
                assertTrue(frame.bottom <= bottom || (frame.left >= 109*d && frame.right <= w - 109*d))
                if (i == 0 || i == 1000) {
                    val target = if (i == 0) spec.pillBounds else card
                    assertEquals(target.left, frame.left, 0.01f)
                    assertEquals(target.top, frame.top, 0.01f)
                    assertEquals(target.right, frame.right, 0.01f)
                    assertEquals(target.bottom, frame.bottom, 0.01f)
                }
            }
        }
    }

    @Test fun placeholdersAndRepeatedMetadataCannotFlashOrExtendDeadline() {
        val gate = ArtworkGate()
        assertFalse(ArtworkGate.usable(48, 200))
        assertFalse(ArtworkGate.usable(512, 0))
        assertTrue(ArtworkGate.usable(512, 140))
        assertEquals(ArtworkGate.Decision.ACCEPT, gate.decide("A", 1, 0))
        assertEquals(ArtworkGate.Decision.HOLD, gate.decide("B", null, 10))
        assertEquals(ArtworkGate.Decision.HOLD, gate.decide("B", 1, 60))
        assertEquals(ArtworkGate.Decision.ACCEPT, gate.decide("B", 2, 150))
        assertEquals(ArtworkGate.Decision.HOLD, gate.decide("B", null, 160))
        assertEquals(ArtworkGate.Decision.HOLD, gate.decide("C", null, 200))
        assertEquals(ArtworkGate.Decision.HOLD, gate.decide("C", null, 1099))
        assertEquals(ArtworkGate.Decision.CLEAR, gate.decide("C", null, 1100))
        assertEquals(ArtworkGate.Decision.ACCEPT, gate.decide("C", 3, 1250))
    }

    @Test fun rapidSkipCancelsPreviousDeadlineAndSameAlbumCanBeReused() {
        val gate = ArtworkGate()
        gate.decide("A", 7, 0)
        gate.decide("B", null, 100)
        gate.decide("C", null, 700)
        assertEquals(ArtworkGate.Decision.HOLD, gate.decide("C", null, 1000))
        assertEquals(ArtworkGate.Decision.ACCEPT, gate.decide("C", 7, 1600))
    }

    @Test fun heroAndBackdropStayTogetherEvenOnInterruptedAndFastCloses() {
        val c = ImmersiveMediaController(3f)
        fun advance() {
            c.step(dt)
            assertTrue(c.backdropAlpha in 0f..1f)
            if (c.flight > 0f) assertTrue(c.backdropAlpha > 0f)
            if (c.flight >= 0.45f && c.pullFraction == 0f) assertEquals(1f, c.backdropAlpha, 0f)
        }
        for (count in 1..60) {
            c.expand()
            repeat(count) { advance() }
            c.collapse()
            repeat(5) { advance() }
            c.expand()
            repeat(120) { advance() }
            c.scrubClose(230f)
            repeat(15) { advance() }
            assertTrue(c.pullFraction > 0f && c.flight > 0.85f)
            c.release(230f, count * 100f)
            repeat(120) { advance() }
            assertEquals(State.HIDDEN, c.state)
            assertEquals(0f, c.backdropAlpha, 0f)
        }
    }

    @Test fun closingCoverFitsTheMovingShellThroughTheEntireHandoff() {
        for (m in devices) {
            val spec = layoutFor(m)
            val shell = CardFrame()
            val cover = HeroFrame()
            for (scale in listOf(1f, 0.93f, 0.86f)) {
                for (step in 250 downTo 0) {
                    val p = step / 1000f
                    spec.interpolateCard(shell, p)
                    spec.interpolateHero(cover, p, scale)
                    assertTrue("top at $p on $m", cover.top >= shell.top - 0.001f)
                    assertTrue("bottom at $p on $m", cover.top + cover.size <= shell.bottom + 0.001f)
                    assertTrue(cover.left >= shell.left - 0.001f)
                    assertTrue(cover.left + cover.size <= shell.right + 0.001f)
                    assertTrue(cover.docked)
                    assertEquals(0f, cover.feather, 0f)
                    assertEquals(0f, cover.shadow, 0f)
                }
            }
        }
    }

    @Test fun closingReusesUpdatedReturnBoundsWithoutJumpingAtQuarterProgress() {
        for (m in devices) {
            val spec = layoutFor(m)
            val d = m.density
            val cx = spec.pillBounds.cx
            val bottom = spec.pillBounds.bottom
            val frame = HeroFrame()
            val shell = CardFrame()
            for (height in listOf(38, 45, 52)) {
                val pill = MediaBox(cx - 100*d, bottom - height*d, cx + 100*d, bottom)
                val icon = MediaBox(pill.left + 6*d, pill.cy - 16*d, pill.left + 38*d, pill.cy + 16*d)
                spec.returnPillBounds = pill
                spec.returnArtBounds = icon
                spec.interpolateHero(frame, 0.251f, 1f)
                for (step in 250 downTo 0) {
                    val oldTop = frame.top
                    val oldLeft = frame.left
                    val oldSize = frame.size
                    val p = step / 1000f
                    spec.interpolateCard(shell, p)
                    spec.interpolateHero(frame, p, 1f, shell)
                    assertTrue(kotlin.math.abs(frame.top - oldTop) < 4*d)
                    assertTrue(kotlin.math.abs(frame.left - oldLeft) < 4*d)
                    assertTrue(kotlin.math.abs(frame.size - oldSize) < 4*d)
                    assertTrue(frame.top >= shell.top - 0.001f)
                    assertTrue(frame.top + frame.size <= shell.bottom + 0.001f)
                }
                assertEquals(icon.left, frame.left, 0.01f)
                assertEquals(icon.top, frame.top, 0.01f)
                assertEquals(icon.width, frame.size, 0.01f)
            }
        }
    }

    @Test fun closingContentDisappearsBeforePillHandoffEvenOnFastRelease() {
        for (speed in listOf(0f, 1400f, 6000f)) {
            val c = ImmersiveMediaController(3f)
            c.expand()
            repeat(120) { c.step(dt) }
            assertEquals(1f, c.cardContentAlpha, 0.0001f)
            c.scrubClose(240f)
            repeat(12) { c.step(dt) }
            c.release(240f, speed)
            var tailFrames = 0
            var lastAlpha = 1f
            repeat(120) {
                c.step(dt)
                assertTrue(c.cardContentAlpha <= lastAlpha)
                lastAlpha = c.cardContentAlpha
                if (c.flight <= 0.52f) assertEquals(0f, c.cardContentAlpha, 0f)
                if (c.flight <= 0.25f) {
                    if (c.flight > 0f) tailFrames++
                    assertEquals(0f, c.cardContentAlpha, 0f)
                }
            }
            assertTrue(tailFrames > 0)
            assertEquals(State.HIDDEN, c.state)
        }
    }

    private fun shown(playing: Boolean = true) = ImmersiveMediaController(3f).apply {
        expand()
        setPlaying(playing)
        repeat(120) { step(dt) }
        assertEquals(State.SHOWN, state)
    }

    private fun assertSleepsWithoutOvershoot(c: ImmersiveMediaController): Int {
        var frames = 0
        var last = c.flight
        while (c.state != State.HIDDEN && frames < 120) {
            c.step(dt)
            frames++
            for (x in listOf(c.progress, c.velocity, c.artProgress, c.artVelocity, c.playScale, c.backdropAlpha)) {
                assertTrue("not finite at frame $frames", x.isFinite())
            }
            assertTrue(c.progress >= 0f && c.artProgress >= 0f)
            assertTrue("bounced back at frame $frames", c.flight <= last)
            last = c.flight
        }
        assertEquals(State.HIDDEN, c.state)
        assertEquals(0f, c.progress, 0f)
        assertEquals(0f, c.artProgress, 0f)
        assertEquals(0f, c.velocity, 0f)
        assertEquals(0f, c.backdropAlpha, 0f)
        assertFalse(c.moving)
        assertFalse(c.fallingAsleep)
        return frames
    }

    @Test fun sleepIntoFullAodDocksWithoutOvershootBeforeTheHandoffGraceEnds() {
        assertEquals(SpringSpec(0f, 0.26f), ColorOsSpring.IMMER_SLEEP_EXIT)
        for (playing in listOf(true, false)) {
            val c = shown(playing)
            c.collapse(fast = true)
            assertTrue(c.fallingAsleep)
            assertEquals(1f, c.progress, 0f)
            val frames = assertSleepsWithoutOvershoot(c)
            // One frame must not be enough (the old hard cut), and the Pill only waits this long.
            assertTrue("took $frames frames", frames > 12)
            assertTrue("took $frames frames", frames * dt * 1000f <= PillConstants.FULL_AOD_HANDOFF_GRACE_MS)
        }
    }

    @Test fun sleepDuringAnOpenFlightOrADragNeverBouncesOrReopens() {
        for (count in 1..60) {
            val c = ImmersiveMediaController(3f)
            c.expand()
            repeat(count) { c.step(dt) }
            c.scrubClose(230f)
            repeat(count % 15) { c.step(dt) }
            val flight = c.flight
            c.collapse(fast = true)
            assertEquals(flight, c.flight, 0f)
            // The finger is still down: neither the drag nor a late release may take over again.
            c.scrubClose(20f)
            c.release(0f, 0f, cancelled = true)
            c.collapse()
            assertTrue(c.fallingAsleep)
            var frames = 0
            while (c.state != State.HIDDEN) {
                c.step(dt)
                assertTrue(c.flight.isFinite() && c.velocity.isFinite() && c.artVelocity.isFinite())
                assertTrue(++frames < 60)
            }
        }
    }

    @Test fun lateFramePausesTheSleepExitInsteadOfJumping() {
        // SystemUI is busiest right as the panel starts to sleep, so frames of 50 ms do happen there.
        val c = shown()
        c.collapse(fast = true)
        repeat(6) { c.step(dt) }
        val before = c.flight
        c.step(0.05f)
        val late = before - c.flight
        val next = c.flight
        c.step(1f / 60f)
        assertTrue("late frame moved $late", late < 1.6f * (next - c.flight))
    }

    @Test fun coverRisesAboveTheGlassOnlyAfterTheLabelsAreGone() {
        val c = shown()
        assertEquals(0f, c.coverOverGlass, 0f)
        c.collapse(fast = true)
        var last = 0f
        while (c.state != State.HIDDEN) {
            c.step(dt)
            val a = c.coverOverGlass
            assertTrue(a >= last || c.state == State.HIDDEN)
            // Never over readable labels or a pulled scene, never missing from the shrinking shell.
            if (a > 0f) assertEquals(0f, c.cardContentAlpha, 0f)
            if (a > 0f) assertEquals(0f, c.pullFraction, 0f)
            if (c.flight <= 0.34f) assertEquals(1f, a, 0.001f)
            assertTrue("pop of ${a - last}", a - last < 0.6f)
            last = a
        }
    }

    @Test fun repeatedSleepSignalsDoNotRestartTheExit() {
        val once = shown()
        val repeated = shown()
        once.collapse(fast = true)
        while (once.state != State.HIDDEN) {
            repeated.collapse(fast = true)
            once.step(dt)
            repeated.step(dt)
            assertEquals(once.state, repeated.state)
            assertEquals(once.flight, repeated.flight, 0f)
        }
    }

    @Test fun darkPanelOrMissingFullAodSnapsInsteadOfAnimating() {
        assertTrue(ImmersiveMediaController.collapsesOnSleep(fullAodEnabled = true, displayState = Display.STATE_ON))
        assertTrue(ImmersiveMediaController.collapsesOnSleep(fullAodEnabled = true, displayState = Display.STATE_DOZE))
        assertFalse(ImmersiveMediaController.collapsesOnSleep(fullAodEnabled = true, displayState = Display.STATE_OFF))
        assertFalse(ImmersiveMediaController.collapsesOnSleep(true, Display.STATE_DOZE_SUSPEND))
        assertFalse(ImmersiveMediaController.collapsesOnSleep(fullAodEnabled = false, displayState = Display.STATE_ON))

        // Panel turns off halfway through the animated exit: gone in zero frames.
        val c = shown()
        c.collapse(fast = true)
        repeat(8) { c.step(dt) }
        assertTrue(c.flight > 0.1f)
        c.dismissImmediately()
        assertEquals(State.HIDDEN, c.state)
        assertEquals(0f, c.flight, 0f)
        assertFalse(c.moving)
        assertFalse(c.fallingAsleep)
    }

    @Test fun reopeningAfterSleepUsesTheOrdinaryExitAgain() {
        fun framesToClose(c: ImmersiveMediaController): Int {
            var frames = 0
            c.collapse()
            assertFalse(c.fallingAsleep)
            while (c.state != State.HIDDEN) { c.step(dt); frames++ }
            return frames
        }
        val c = shown()
        c.collapse(fast = true)
        val asleep = assertSleepsWithoutOvershoot(c)
        c.expand()
        c.setPlaying(true)
        repeat(120) { c.step(dt) }
        val ordinary = framesToClose(c)
        assertEquals(framesToClose(shown()), ordinary)
        assertTrue(asleep < ordinary)
    }

    @Test fun sleepingCoverLandsOnThePillWhileItShrinksForAod() {
        for (m in devices) {
            val spec = layoutFor(m)
            val d = m.density
            val pill = spec.pillBounds
            val icon = spec.pillArtBounds
            val fod = spec.safeFodExclusionRect
            val c = ImmersiveMediaController(d)
            val aod = Spring1D(1f, ColorOsSpring.AOD_SCALE_SLEEP, valueThreshold = 0.0005f)
            val shell = CardFrame()
            val cover = HeroFrame()
            fun shrink(b: MediaBox, k: Float) = MediaBox(
                pill.cx + (b.left - pill.cx) * k, pill.cy + (b.top - pill.cy) * k,
                pill.cx + (b.right - pill.cx) * k, pill.cy + (b.bottom - pill.cy) * k
            )
            c.expand()
            repeat(120) { c.step(dt) }
            aod.setTarget(ColorOsSpring.AOD_SCALE)
            c.collapse(fast = true)
            while (true) {
                aod.step(dt)
                c.step(dt)
                if (c.state == State.HIDDEN) break
                spec.returnPillBounds = shrink(pill, aod.value)
                spec.returnArtBounds = shrink(icon, aod.value)
                spec.interpolateCard(shell, c.flight)
                spec.interpolateHero(cover, c.flight, c.playScale, shell)
                assertTrue(cover.left.isFinite() && cover.top.isFinite() && cover.size > 0f)
                assertFalse("FOD collision at ${c.flight} on $m", !fod.isEmpty &&
                    cover.left < fod.right && cover.left + cover.size > fod.left &&
                    cover.top < fod.bottom && cover.top + cover.size > fod.top)
            }
            // The last drawn frame is what the real Pill artwork replaces.
            assertTrue(aod.value < 0.95f)
            assertEquals(spec.returnArtBounds.left, cover.left, 2f * d)
            assertEquals(spec.returnArtBounds.top, cover.top, 3f * d)
            assertEquals(spec.returnArtBounds.width, cover.size, 3f * d)
        }
    }
}
