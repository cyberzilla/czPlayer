package com.czplayer.core.autoskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class PbfAndAutoSkipTest {

    @Test
    fun `parse UTF-16LE BOM with PlayInfo, star in title, and large hex thumbnail`() {
        val rawText = buildString {
            append("[PlayInfo]\r\n")
            append("LastPlayTime=42000\r\n")
            append("[Bookmark]\r\n")
            append("1=30000*Adegan *1 [skip]*DEADBEEF00112233\r\n")
            append("0=5000*Bookmark Favorit*AABB\r\n")
            append("2=45000*[/skip] End*\r\n")
        }
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val bytes = bom + rawText.toByteArray(StandardCharsets.UTF_16LE)

        val doc = PbfParser.parse(bytes)
        assertEquals(PbfEncoding.UTF_16LE, doc.encoding)
        assertTrue(doc.hasBom)
        assertEquals(1, doc.otherSections.size)
        assertEquals("PlayInfo", doc.otherSections[0].name)
        assertEquals(listOf("LastPlayTime=42000"), doc.otherSections[0].rawLines)
        assertEquals(3, doc.bookmarks.size)

        val skipBookmark = doc.bookmarks.first { it.index == 1 }
        assertEquals("Adegan *1 [skip]", skipBookmark.rawTitle)
        assertEquals("DEADBEEF00112233", skipBookmark.hexData)
        assertTrue(skipBookmark.isSkipControl)

        val userBookmark = doc.bookmarks.first { it.index == 0 }
        assertFalse(userBookmark.isSkipControl)

        val zones = SkipZoneResolver.resolve(doc)
        assertEquals(1, zones.size)
        assertEquals(30_000L, zones[0].startMs)
        assertEquals(45_000L, zones[0].endMs)
        assertEquals(SkipAction.SKIP, zones[0].action)
    }

    @Test
    fun `detect BOM-less UTF-16LE and Unicode Japanese Arabic titles`() {
        val rawText = "[Bookmark]\r\n0=10000*オープニング +15s*\r\n1=60000*مشهد [mute] +10s*\r\n"
        val bomlessUtf16Le = rawText.toByteArray(StandardCharsets.UTF_16LE)

        val doc = PbfParser.parse(bomlessUtf16Le)
        assertEquals(PbfEncoding.UTF_16LE, doc.encoding)
        assertFalse(doc.hasBom)

        val zones = SkipZoneResolver.resolve(doc)
        assertEquals(2, zones.size)
        assertEquals(SkipAction.SKIP, zones[0].action)
        assertEquals(15_000L, zones[0].durationMs)

        assertEquals(SkipAction.MUTE, zones[1].action)
        assertEquals(10_000L, zones[1].durationMs)
    }

    @Test
    fun `non-destructive PbfWriter preserves PlayInfo and non-skip bookmarks in UTF-16LE BOM`() {
        val originalText = "[PlayInfo]\r\nPlayCount=3\r\n[Bookmark]\r\n0=12000*Catatan Penting*CAFE\r\n"
        val originalDoc = PbfParser.parse(
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + originalText.toByteArray(StandardCharsets.UTF_16LE)
        )

        val zones = listOf(
            SkipZone(
                id = "z1",
                startMs = 50_000L,
                endMs = 65_000L,
                action = SkipAction.BLUR,
                label = "Segmen Blur"
            )
        )
        val updatedDoc = PbfWriter.buildUpdatedDocument(originalDoc, zones)
        val outBytes = PbfWriter.serializeToBytes(updatedDoc)

        assertEquals(0xFF.toByte(), outBytes[0])
        assertEquals(0xFE.toByte(), outBytes[1])

        val reparsed = PbfParser.parse(outBytes)
        assertEquals("PlayInfo", reparsed.otherSections.single().name)
        assertEquals("PlayCount=3", reparsed.otherSections.single().rawLines.single())
        assertTrue(reparsed.bookmarks.any { it.rawTitle == "Catatan Penting" && it.hexData == "CAFE" })

        val resolvedZones = SkipZoneResolver.resolve(reparsed)
        assertEquals(1, resolvedZones.size)
        assertEquals(SkipAction.BLUR, resolvedZones[0].action)
        assertEquals(50_000L, resolvedZones[0].startMs)
        assertEquals(65_000L, resolvedZones[0].endMs)
    }

    @Test
    fun `merge overlapping zones and prioritize SKIP over MUTE`() {
        val zones = listOf(
            SkipZone(id = "m1", startMs = 10_000L, endMs = 25_000L, action = SkipAction.MUTE),
            SkipZone(id = "s1", startMs = 15_000L, endMs = 20_000L, action = SkipAction.SKIP)
        )
        val normalized = SkipZoneResolver.normalizeZones(zones)
        assertEquals(3, normalized.size)
        assertEquals(10_000L to 15_000L, normalized[0].startMs to normalized[0].endMs)
        assertEquals(SkipAction.MUTE, normalized[0].action)
        assertEquals(15_000L to 20_000L, normalized[1].startMs to normalized[1].endMs)
        assertEquals(SkipAction.SKIP, normalized[1].action)
        assertEquals(20_000L to 25_000L, normalized[2].startMs to normalized[2].endMs)
        assertEquals(SkipAction.MUTE, normalized[2].action)
    }

    @Test
    fun `AutoSkipController Strict Mode lookahead, rewind guard, blur overlay, no bypass, no undo`() {
        var now = 1000L
        val controller = AutoSkipController(clockMs = { now })
        val zones = listOf(
            SkipZone(id = "z1", startMs = 60_000L, endMs = 90_000L, action = SkipAction.SKIP, label = "Adegan 1"),
            SkipZone(id = "b1", startMs = 120_000L, endMs = 130_000L, action = SkipAction.BLUR, label = "Blur 1")
        )
        controller.configure(
            zones,
            AutoSkipSettings(enabled = true, profile = AutoSkipProfile.STRICT, lookaheadMs = 150L, blurAlsoMutesAudio = true)
        )

        assertFalse(controller.shouldShowSeekbarMarkers())
        assertTrue(controller.shouldDisableScrubbingPreviewAt(75_000L))

        val (cmd, overlay) = controller.onPlaybackPosition(59_880L, durationMs = 300_000L, playbackSpeed = 1.0)
        assertTrue(cmd is SkipCommand.SeekTo)
        val seekCmd = cmd as SkipCommand.SeekTo
        assertEquals(90_000L, seekCmd.targetMs)
        assertTrue(seekCmd.showBlackoutCurtain)
        assertFalse(seekCmd.showUndoBanner)
        assertTrue(overlay.isCurtainActive)
        assertTrue(overlay.isZoneMuted)
        assertNull(controller.undoLastSkip())

        controller.onSeekCompleted()

        // Inside BLUR zone: isZoneBlurred and isZoneMuted are active
        val (blurCmd, blurOverlay) = controller.onPlaybackPosition(125_000L, durationMs = 300_000L)
        assertEquals(SkipCommand.None, blurCmd)
        assertTrue(blurOverlay.isZoneBlurred)
        assertTrue(blurOverlay.isZoneMuted)

        // Rewind guard
        val rewindTarget = controller.onUserSeekRequested(fromPositionMs = 92_000L, rawTargetMs = 82_000L, durationMs = 300_000L)
        assertEquals(55_000L, rewindTarget)

        // Forward manual seek into zone in Strict Mode jumps to endMs
        val forwardTarget = controller.onUserSeekRequested(fromPositionMs = 10_000L, rawTargetMs = 70_000L, durationMs = 300_000L)
        assertEquals(90_000L, forwardTarget)
    }

    @Test
    fun `AutoSkipController Convenience Mode supports bypass and 3s Undo`() {
        var now = 1000L
        val controller = AutoSkipController(clockMs = { now })
        val zone = SkipZone(id = "intro", startMs = 20_000L, endMs = 50_000L, action = SkipAction.SKIP)
        controller.configure(
            listOf(zone),
            AutoSkipSettings(enabled = true, profile = AutoSkipProfile.CONVENIENCE)
        )

        assertTrue(controller.shouldShowSeekbarMarkers())
        val (cmd, overlay) = controller.onPlaybackPosition(20_000L, durationMs = 300_000L)
        assertTrue(cmd is SkipCommand.SeekTo)
        assertTrue((cmd as SkipCommand.SeekTo).showUndoBanner)
        assertNotNull(overlay.pendingUndo)

        now += 1000L
        val returnPos = controller.undoLastSkip()
        assertEquals(20_000L, returnPos)

        val (cmdAfterUndo, _) = controller.onPlaybackPosition(25_000L, durationMs = 300_000L)
        assertEquals(SkipCommand.None, cmdAfterUndo)
    }

    @Test
    fun `AutoSkipController handles 0ms start, end-of-video completion, and subtitle suppression with delay`() {
        val controller = AutoSkipController()
        val zones = listOf(
            SkipZone(id = "start", startMs = 0L, endMs = 10_000L, action = SkipAction.SKIP),
            SkipZone(id = "end", startMs = 95_000L, endMs = 100_000L, action = SkipAction.SKIP)
        )
        controller.configure(zones, AutoSkipSettings(enabled = true, profile = AutoSkipProfile.STRICT))

        val initialCmd = controller.onInitialLoad(durationMs = 100_000L)
        assertTrue(initialCmd is SkipCommand.SeekTo)
        assertEquals(10_000L, (initialCmd as SkipCommand.SeekTo).targetMs)

        val (endCmd, _) = controller.onPlaybackPosition(94_900L, durationMs = 100_000L)
        assertTrue(endCmd is SkipCommand.CompletePlayback)

        assertTrue(controller.shouldSuppressSubtitle(93_000L, 96_000L, subtitleDelayMs = 3000L))
        assertFalse(controller.shouldSuppressSubtitle(20_000L, 22_000L, subtitleDelayMs = 0L))
    }

    @Test
    fun `parse and execute native PotPlayer PlaySkip section with UTF-16LE BOM`() {
        val rawPlaySkip = "[PlaySkip]\r\n0=1*6912843*4670\r\n1=0*1200000*8000\r\n2=\r\n"
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
        val bytes = bom + rawPlaySkip.toByteArray(StandardCharsets.UTF_16LE)

        val doc = PbfParser.parse(bytes)
        assertEquals(PbfEncoding.UTF_16LE, doc.encoding)
        assertTrue(doc.hasBom)
        assertEquals(2, doc.playSkips.size)
        assertTrue(doc.playSkips[0].enabled)
        assertEquals(6_912_843L, doc.playSkips[0].startMs)
        assertEquals(4_670L, doc.playSkips[0].durationMs)
        assertFalse(doc.playSkips[1].enabled)

        val zones = SkipZoneResolver.resolve(doc, videoDurationMs = 7_581_000L)
        assertEquals(1, zones.size)
        assertEquals(6_912_843L, zones[0].startMs)
        assertEquals(6_917_513L, zones[0].endMs)
        assertEquals(SkipAction.SKIP, zones[0].action)

        val updated = PbfWriter.buildUpdatedDocument(doc, zones)
        val outBytes = PbfWriter.serializeToBytes(updated)
        val reparsed = PbfParser.parse(outBytes)
        assertEquals(2, reparsed.playSkips.size)
        assertTrue(reparsed.bookmarks.isEmpty())

        val controller = AutoSkipController()
        controller.configure(zones, AutoSkipSettings(enabled = true, profile = AutoSkipProfile.STRICT, lookaheadMs = 120L))
        val (cmd, _) = controller.onPlaybackPosition(6_912_750L, durationMs = 7_581_000L)
        assertTrue(cmd is SkipCommand.SeekTo)
        assertEquals(6_917_513L, (cmd as SkipCommand.SeekTo).targetMs)
    }

    @Test
    fun `normalizeZones resolves 3-way nested overlaps in sorted non-overlapping order`() {
        val zones = listOf(
            SkipZone(id = "m", startMs = 10_000L, endMs = 30_000L, action = SkipAction.MUTE, label = "M"),
            SkipZone(id = "s", startMs = 12_000L, endMs = 18_000L, action = SkipAction.SKIP, label = "S"),
            SkipZone(id = "b", startMs = 14_000L, endMs = 20_000L, action = SkipAction.BLUR, label = "B")
        )
        val normalized = SkipZoneResolver.normalizeZones(zones)
        assertEquals(4, normalized.size)
        assertEquals(Triple(10_000L, 12_000L, SkipAction.MUTE), Triple(normalized[0].startMs, normalized[0].endMs, normalized[0].action))
        assertEquals(Triple(12_000L, 18_000L, SkipAction.SKIP), Triple(normalized[1].startMs, normalized[1].endMs, normalized[1].action))
        assertEquals(Triple(18_000L, 20_000L, SkipAction.BLUR), Triple(normalized[2].startMs, normalized[2].endMs, normalized[2].action))
        assertEquals(Triple(20_000L, 30_000L, SkipAction.MUTE), Triple(normalized[3].startMs, normalized[3].endMs, normalized[3].action))
    }

    @Test
    fun `PbfWriter roundtrip preserves MUTE and BLUR zones even with keywords in label and non-skip bookmarks like Weekend`() {
        val originalText = "[Bookmark]\r\n0=5000*Weekend Trip*AA\r\n"
        val originalDoc = PbfParser.parse(originalText.toByteArray(StandardCharsets.UTF_8))
        val zones = listOf(
            SkipZone(id = "b1", startMs = 20_000L, endMs = 30_000L, action = SkipAction.BLUR, label = "Bad End mute"),
            SkipZone(id = "m1", startMs = 40_000L, endMs = 50_000L, action = SkipAction.MUTE, label = "Stop talking")
        )
        val outBytes = PbfWriter.serializeToBytes(PbfWriter.buildUpdatedDocument(originalDoc, zones))
        val reparsed = PbfParser.parse(outBytes)
        assertTrue(reparsed.bookmarks.any { it.rawTitle == "Weekend Trip" && !it.isSkipControl })

        val resolved = SkipZoneResolver.resolve(reparsed)
        assertEquals(2, resolved.size)
        assertEquals(SkipAction.BLUR, resolved[0].action)
        assertEquals("Bad End mute", resolved[0].label)
        assertEquals(SkipAction.MUTE, resolved[1].action)
        assertEquals("Stop talking", resolved[1].label)
    }
}
