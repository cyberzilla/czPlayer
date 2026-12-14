package com.czplayer.core.autoskip

import com.czplayer.core.subtitle.SubtitleCharsetDetector
import com.czplayer.core.subtitle.SubtitleSuppressor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

class EdgeCaseAndSubtitleTest {

    @Test
    fun `empty pbf file and orphan tags are handled safely`() {
        val emptyDoc = PbfParser.parse(ByteArray(0))
        assertTrue(emptyDoc.bookmarks.isEmpty())
        assertTrue(SkipZoneResolver.resolve(emptyDoc).isEmpty())

        val orphanText = "[Bookmark]\r\n0=5000*End*\r\n1=15000*Skip Start*\r\n2=30000*Skip Start [mute]*\r\n3=40000*End*\r\n"
        val doc = PbfParser.parse(orphanText.toByteArray(StandardCharsets.UTF_8))
        val zones = SkipZoneResolver.resolve(doc)
        assertEquals(1, zones.size)
        assertEquals(30_000L, zones[0].startMs)
        assertEquals(40_000L, zones[0].endMs)
        assertEquals(SkipAction.MUTE, zones[0].action)
    }

    @Test
    fun `range mode pairs consecutive neutral bookmarks and global shift clamps at zero`() {
        val text = "[Bookmark]\r\n0=10000*Point A*\r\n1=20000*Point B*\r\n2=50000*Point C*\r\n3=60000*Point D*\r\n"
        val doc = PbfParser.parse(text.toByteArray(StandardCharsets.UTF_8))
        val zones = SkipZoneResolver.resolve(doc, rangeMode = true)
        assertEquals(2, zones.size)
        assertEquals(10_000L to 20_000L, zones[0].startMs to zones[0].endMs)
        assertEquals(50_000L to 60_000L, zones[1].startMs to zones[1].endMs)

        val shifted = PbfWriter.shiftSkipZones(zones, offsetMs = -15_000L)
        assertEquals(2, shifted.size)
        assertEquals(0L to 5_000L, shifted[0].startMs to shifted[0].endMs)
        assertEquals(35_000L to 45_000L, shifted[1].startMs to shifted[1].endMs)
    }

    @Test
    fun `contiguous rewind guard jumps cleanly before chained skip zones and A-B Repeat sanitizes`() {
        val controller = AutoSkipController()
        val zones = listOf(
            SkipZone(id = "z1", startMs = 40_000L, endMs = 48_000L, action = SkipAction.SKIP),
            SkipZone(id = "z2", startMs = 50_000L, endMs = 60_000L, action = SkipAction.SKIP)
        )
        controller.configure(zones, AutoSkipSettings(enabled = true, profile = AutoSkipProfile.STRICT))

        // Rewind from 62s by -10s -> 52s (inside z2) -> 50s - 5s = 45s (inside z1!) -> 40s - 5s = 35s
        val safeTarget = controller.onUserSeekRequested(fromPositionMs = 62_000L, rawTargetMs = 52_000L, durationMs = 180_000L)
        assertEquals(35_000L, safeTarget)

        // A-B Repeat points inside z2 are sanitized
        assertEquals(60_000L, controller.sanitizeAbRepeatPoint(54_000L, isPointB = false))
        assertEquals(50_000L, controller.sanitizeAbRepeatPoint(54_000L, isPointB = true))
    }

    @Test
    fun `subtitle charset detector decodes Shift-JIS and suppressor respects delay`() {
        val sampleJapanese = "1\r\n00:00:10,000 --> 00:00:14,000\r\nこれはテストの日本語字幕です。\r\n".repeat(4)
        val shiftJisBytes = sampleJapanese.toByteArray(Charset.forName("Shift_JIS"))
        val detected = SubtitleCharsetDetector.detectCharset(shiftJisBytes)
        val decoded = String(shiftJisBytes, detected)
        assertTrue(decoded.contains("日本語字幕"))

        val cues = SubtitleSuppressor.parseCues(decoded, "srt")
        assertTrue(cues.isNotEmpty())

        val controller = AutoSkipController()
        controller.configure(
            listOf(SkipZone(id = "s1", startMs = 15_000L, endMs = 20_000L, action = SkipAction.MUTE)),
            AutoSkipSettings(enabled = true, profile = AutoSkipProfile.STRICT)
        )
        // Cue 10s-14s is safe with 0ms delay, suppressed if shifted +2000ms (12s-16s overlaps 15s-20s)
        assertFalse(SubtitleSuppressor.shouldHideSubtitleAt(12_000L, 0L, cues, controller, false))
        assertTrue(SubtitleSuppressor.shouldHideSubtitleAt(15_500L, 2_000L, cues, controller, false))
    }

    @Test
    fun `confirmPromptSkip sets pendingUndo, respects cooldown, and allows subtitle after undo`() {
        var now = 1000L
        val controller = AutoSkipController(clockMs = { now })
        val zone = SkipZone(id = "intro", startMs = 20_000L, endMs = 50_000L, action = SkipAction.SKIP)
        controller.configure(
            listOf(zone),
            AutoSkipSettings(
                enabled = true,
                profile = AutoSkipProfile.CONVENIENCE,
                convenienceBehavior = ConvenienceBehavior.PROMPT_BUTTON
            )
        )

        val (promptCmd, promptOverlay) = controller.onPlaybackPosition(21_000L, durationMs = 200_000L)
        assertTrue(promptCmd is SkipCommand.ShowPrompt)
        assertEquals(zone, promptOverlay.activePromptZone)

        val skipCmd = controller.confirmPromptSkip(zone, durationMs = 200_000L)
        assertTrue(skipCmd is SkipCommand.SeekTo)
        assertTrue((skipCmd as SkipCommand.SeekTo).showUndoBanner)

        // Immediate tick before seek settles should respect cooldown and keep pendingUndo visible
        now += 50L
        val (cooldownCmd, afterOverlay) = controller.onPlaybackPosition(49_500L, durationMs = 200_000L)
        assertEquals(SkipCommand.None, cooldownCmd)
        assertEquals(zone, afterOverlay.pendingUndo?.zone)

        val undoTarget = controller.undoLastSkip()
        assertEquals(20_000L, undoTarget)
        assertFalse(controller.shouldSuppressSubtitle(25_000L, 27_000L, 0L))
    }

    @Test
    fun `onInitialLoad sets cooldown and handles unknown duration seek safely`() {
        var now = 1000L
        val controller = AutoSkipController(clockMs = { now })
        val zeroZone = SkipZone(id = "z0", startMs = 0L, endMs = 15_000L, action = SkipAction.SKIP)
        controller.configure(listOf(zeroZone), AutoSkipSettings(enabled = true, profile = AutoSkipProfile.STRICT))

        val initial = controller.onInitialLoad(durationMs = 120_000L)
        assertTrue(initial is SkipCommand.SeekTo)
        assertEquals(15_000L, (initial as SkipCommand.SeekTo).targetMs)

        // Next tick at 0ms within cooldown should NOT double-trigger
        now += 50L
        val (tickCmd, _) = controller.onPlaybackPosition(0L, durationMs = 120_000L)
        assertEquals(SkipCommand.None, tickCmd)

        // Unknown duration (0L) should still allow user forward seek without clamping to 0
        val seekWhenUnknownDur = controller.onUserSeekRequested(fromPositionMs = 0L, rawTargetMs = 45_000L, durationMs = 0L)
        assertEquals(45_000L, seekWhenUnknownDur)
    }
}
