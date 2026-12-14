package com.czplayer.core.autoskip

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

object PbfWriter {

    private val UTF16_LE_BOM = byteArrayOf(0xFF.toByte(), 0xFE.toByte())
    private const val CRLF = "\r\n"

    fun buildUpdatedDocument(
        existingDocument: PbfDocument?,
        skipZones: List<SkipZone>
    ): PbfDocument {
        val preservedBookmarks = existingDocument?.bookmarks
            ?.filterNot { it.isSkipControl }
            .orEmpty()

        val disabledPlaySkips = existingDocument?.playSkips
            ?.filter { !it.enabled }
            .orEmpty()

        val sortedZones = skipZones.sortedBy { it.startMs }
        val playSkipEntries = mutableListOf<PbfPlaySkipEntry>()
        val bookmarkSkipEntries = mutableListOf<PbfBookmarkEntry>()

        for (zone in sortedZones) {
            if (zone.action == SkipAction.SKIP) {
                playSkipEntries += PbfPlaySkipEntry(
                    index = 0,
                    enabled = true,
                    startMs = zone.startMs.coerceAtLeast(0L),
                    durationMs = (zone.endMs - zone.startMs).coerceAtLeast(1L)
                )
            } else {
                val actionTag = "[${zone.action.tag}]"
                val cleanUserLabel = zone.label.trim()
                val labelPart = if (cleanUserLabel.isNotEmpty()) " $cleanUserLabel" else ""

                bookmarkSkipEntries += PbfBookmarkEntry(
                    index = 0,
                    timestampMs = zone.startMs.coerceAtLeast(0L),
                    rawTitle = "$actionTag Start$labelPart".trim(),
                    hexData = "",
                    isSkipControl = true
                )
                bookmarkSkipEntries += PbfBookmarkEntry(
                    index = 0,
                    timestampMs = zone.endMs.coerceAtLeast(zone.startMs + 1L),
                    rawTitle = "[/${zone.action.tag}] End",
                    hexData = "",
                    isSkipControl = true
                )
            }
        }

        val combinedPlaySkips = (playSkipEntries + disabledPlaySkips)
            .sortedBy { it.startMs }
            .mapIndexed { idx, entry -> entry.copy(index = idx) }

        val combinedBookmarks = (preservedBookmarks + bookmarkSkipEntries)
            .sortedBy { it.timestampMs }
            .mapIndexed { idx, entry -> entry.copy(index = idx) }

        val otherSections = existingDocument?.otherSections.orEmpty()
        val order = existingDocument?.sectionOrder?.toMutableList() ?: mutableListOf()
        if (combinedPlaySkips.isNotEmpty() && order.none { it.equals("PlaySkip", ignoreCase = true) }) {
            order.add(0, "PlaySkip")
        }
        if (combinedBookmarks.isNotEmpty() && order.none { it.equals("Bookmark", ignoreCase = true) }) {
            order += "Bookmark"
        }
        if (order.isEmpty()) {
            order += "PlaySkip"
        }

        return PbfDocument(
            encoding = PbfEncoding.UTF_16LE,
            hasBom = true,
            bookmarks = combinedBookmarks,
            playSkips = combinedPlaySkips,
            otherSections = otherSections,
            sectionOrder = order
        )
    }

    fun shiftTimestamps(document: PbfDocument, offsetMs: Long): PbfDocument {
        val shiftedBookmarks = document.bookmarks.map { entry ->
            entry.copy(timestampMs = (entry.timestampMs + offsetMs).coerceAtLeast(0L))
        }
        val shiftedPlaySkips = document.playSkips.map { entry ->
            entry.copy(startMs = (entry.startMs + offsetMs).coerceAtLeast(0L))
        }
        return document.copy(bookmarks = shiftedBookmarks, playSkips = shiftedPlaySkips)
    }

    fun shiftSkipZones(zones: List<SkipZone>, offsetMs: Long, videoDurationMs: Long = Long.MAX_VALUE): List<SkipZone> {
        val shifted = zones.mapNotNull { z ->
            val newStart = (z.startMs + offsetMs).coerceAtLeast(0L)
            val newEnd = (z.endMs + offsetMs).coerceAtLeast(0L)
            if (newEnd <= newStart) null
            else z.copy(
                id = SkipZoneResolver.stableId(newStart, newEnd, z.label),
                startMs = newStart,
                endMs = newEnd
            )
        }
        return SkipZoneResolver.normalizeZones(shifted, videoDurationMs)
    }

    fun serializeToBytes(document: PbfDocument): ByteArray {
        val text = buildText(document)
        val out = ByteArrayOutputStream()
        out.write(UTF16_LE_BOM)
        out.write(text.toByteArray(StandardCharsets.UTF_16LE))
        return out.toByteArray()
    }

    fun writeToStream(document: PbfDocument, outputStream: OutputStream) {
        outputStream.write(serializeToBytes(document))
        outputStream.flush()
    }

    private fun buildText(document: PbfDocument): String {
        val sb = StringBuilder()
        val writtenSections = mutableSetOf<String>()

        fun appendPlaySkipSection() {
            if (document.playSkips.isEmpty() && document.bookmarks.isNotEmpty()) {
                writtenSections += "playskip"
                return
            }
            sb.append("[PlaySkip]").append(CRLF)
            val ordered = document.playSkips
                .sortedBy { it.startMs }
                .mapIndexed { idx, entry -> entry.copy(index = idx) }
            for (entry in ordered) {
                val flag = if (entry.enabled) 1 else 0
                sb.append(entry.index)
                    .append('=')
                    .append(flag)
                    .append('*')
                    .append(entry.startMs)
                    .append('*')
                    .append(entry.durationMs)
                    .append(CRLF)
            }
            // PotPlayer trailing empty index line
            sb.append(ordered.size).append('=').append(CRLF)
            writtenSections += "playskip"
        }

        fun appendBookmarkSection() {
            if (document.bookmarks.isEmpty() && document.playSkips.isNotEmpty()) {
                writtenSections += "bookmark"
                return
            }
            sb.append("[Bookmark]").append(CRLF)
            val ordered = document.bookmarks
                .sortedBy { it.timestampMs }
                .mapIndexed { idx, entry -> entry.copy(index = idx) }
            for (entry in ordered) {
                sb.append(entry.index)
                    .append('=')
                    .append(entry.timestampMs)
                    .append('*')
                    .append(entry.rawTitle)
                    .append('*')
                    .append(entry.hexData)
                    .append(CRLF)
            }
            writtenSections += "bookmark"
        }

        for (secName in document.sectionOrder) {
            when {
                secName.equals("PlaySkip", ignoreCase = true) -> appendPlaySkipSection()
                secName.equals("Bookmark", ignoreCase = true) -> appendBookmarkSection()
                else -> {
                    val section = document.otherSections.firstOrNull { it.name.equals(secName, ignoreCase = true) }
                    if (section != null) {
                        sb.append('[').append(section.name).append(']').append(CRLF)
                        for (line in section.rawLines) {
                            sb.append(line).append(CRLF)
                        }
                        writtenSections += section.name.lowercase()
                    }
                }
            }
        }

        if ("playskip" !in writtenSections && document.playSkips.isNotEmpty()) {
            appendPlaySkipSection()
        }
        if ("bookmark" !in writtenSections && document.bookmarks.isNotEmpty()) {
            appendBookmarkSection()
        }
        for (section in document.otherSections) {
            if (section.name.lowercase() !in writtenSections) {
                sb.append('[').append(section.name).append(']').append(CRLF)
                for (line in section.rawLines) {
                    sb.append(line).append(CRLF)
                }
            }
        }

        return sb.toString()
    }
}
