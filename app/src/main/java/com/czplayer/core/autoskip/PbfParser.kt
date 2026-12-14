package com.czplayer.core.autoskip

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

object PbfParser {

    fun parse(bytes: ByteArray): PbfDocument {
        if (bytes.isEmpty()) {
            return PbfDocument()
        }
        val (encoding, hasBom, payloadOffset) = detectEncoding(bytes)
        val charset = toCharset(encoding)
        return ByteArrayInputStream(bytes, payloadOffset, bytes.size - payloadOffset).use { stream ->
            parseStream(stream, charset, encoding, hasBom)
        }
    }

    fun parse(inputStream: InputStream): PbfDocument {
        val bytes = inputStream.readBytes()
        return parse(bytes)
    }

    internal fun detectEncoding(bytes: ByteArray): Triple<PbfEncoding, Boolean, Int> {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) {
                return Triple(PbfEncoding.UTF_16LE, true, 2)
            }
            if (b0 == 0xFE && b1 == 0xFF) {
                return Triple(PbfEncoding.UTF_16BE, true, 2)
            }
        }
        if (bytes.size >= 3) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) {
                return Triple(PbfEncoding.UTF_8, true, 3)
            }
        }

        // Heuristic detection for BOM-less UTF-16LE / UTF-16BE
        val sampleLen = minOf(bytes.size, 256)
        if (sampleLen >= 4) {
            var evenNulls = 0
            var oddNulls = 0
            for (i in 0 until sampleLen) {
                if (bytes[i].toInt() == 0) {
                    if (i % 2 == 0) evenNulls++ else oddNulls++
                }
            }
            val threshold = sampleLen / 8
            if (oddNulls > threshold && oddNulls > evenNulls * 2) {
                return Triple(PbfEncoding.UTF_16LE, false, 0)
            }
            if (evenNulls > threshold && evenNulls > oddNulls * 2) {
                return Triple(PbfEncoding.UTF_16BE, false, 0)
            }
        }

        return Triple(PbfEncoding.UTF_8, false, 0)
    }

    private fun toCharset(encoding: PbfEncoding): Charset = when (encoding) {
        PbfEncoding.UTF_16LE -> StandardCharsets.UTF_16LE
        PbfEncoding.UTF_16BE -> StandardCharsets.UTF_16BE
        PbfEncoding.UTF_8 -> StandardCharsets.UTF_8
    }

    private fun parseStream(
        stream: InputStream,
        charset: Charset,
        encoding: PbfEncoding,
        hasBom: Boolean
    ): PbfDocument {
        val bookmarks = mutableListOf<PbfBookmarkEntry>()
        val playSkips = mutableListOf<PbfPlaySkipEntry>()
        val otherSections = mutableListOf<PbfSection>()
        val sectionOrder = mutableListOf<String>()

        var currentSectionName: String? = null
        val currentOtherLines = mutableListOf<String>()

        fun flushSection() {
            val name = currentSectionName ?: return
            if (!name.equals("Bookmark", ignoreCase = true) &&
                !name.equals("PlaySkip", ignoreCase = true)
            ) {
                otherSections += PbfSection(name = name, rawLines = currentOtherLines.toList())
            }
            currentOtherLines.clear()
        }

        BufferedReader(InputStreamReader(stream, charset)).use { reader ->
            var rawLine: String? = reader.readLine()
            while (rawLine != null) {
                val line = rawLine.trimEnd('\r')
                val trimmed = line.trim()
                if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length >= 2) {
                    flushSection()
                    val name = trimmed.substring(1, trimmed.length - 1).trim()
                    currentSectionName = name
                    if (sectionOrder.none { it.equals(name, ignoreCase = true) }) {
                        sectionOrder += name
                    }
                } else if (currentSectionName?.equals("Bookmark", ignoreCase = true) == true) {
                    if (trimmed.isNotEmpty()) {
                        parseBookmarkLine(line)?.let { bookmarks += it }
                    }
                } else if (currentSectionName?.equals("PlaySkip", ignoreCase = true) == true) {
                    if (trimmed.isNotEmpty()) {
                        parsePlaySkipLine(line)?.let { playSkips += it }
                    }
                } else if (currentSectionName != null) {
                    currentOtherLines += line
                }
                rawLine = reader.readLine()
            }
            flushSection()
        }

        if (sectionOrder.none { it.equals("PlaySkip", ignoreCase = true) } &&
            sectionOrder.none { it.equals("Bookmark", ignoreCase = true) }
        ) {
            sectionOrder.add(0, "PlaySkip")
        }

        return PbfDocument(
            encoding = encoding,
            hasBom = hasBom,
            bookmarks = bookmarks,
            playSkips = playSkips,
            otherSections = otherSections,
            sectionOrder = sectionOrder
        )
    }

    internal fun parsePlaySkipLine(line: String): PbfPlaySkipEntry? {
        val eqIdx = line.indexOf('=')
        if (eqIdx <= 0) return null
        val index = line.substring(0, eqIdx).trim().toIntOrNull() ?: return null
        val payload = line.substring(eqIdx + 1).trim()
        if (payload.isEmpty()) return null

        val parts = payload.split('*')
        return when {
            parts.size >= 3 -> {
                val enabledVal = parts[0].trim().toIntOrNull() ?: 1
                val startMs = parts[1].trim().toLongOrNull()?.coerceAtLeast(0L) ?: return null
                val durationMs = parts[2].trim().toLongOrNull()?.coerceAtLeast(0L) ?: return null
                val title = if (parts.size >= 4) parts.drop(3).joinToString("*").trim() else ""
                PbfPlaySkipEntry(
                    index = index,
                    enabled = enabledVal != 0,
                    startMs = startMs,
                    durationMs = durationMs,
                    title = title
                )
            }
            parts.size == 2 -> {
                val startMs = parts[0].trim().toLongOrNull()?.coerceAtLeast(0L) ?: return null
                val durationMs = parts[1].trim().toLongOrNull()?.coerceAtLeast(0L) ?: return null
                PbfPlaySkipEntry(
                    index = index,
                    enabled = true,
                    startMs = startMs,
                    durationMs = durationMs
                )
            }
            else -> null
        }
    }

    internal fun parseBookmarkLine(line: String): PbfBookmarkEntry? {
        val eqIdx = line.indexOf('=')
        if (eqIdx <= 0) return null

        val index = line.substring(0, eqIdx).trim().toIntOrNull() ?: return null
        val payload = line.substring(eqIdx + 1)

        val firstStar = payload.indexOf('*')
        if (firstStar < 0) {
            val ts = payload.trim().toLongOrNull()?.coerceAtLeast(0L) ?: return null
            return PbfBookmarkEntry(index = index, timestampMs = ts, rawTitle = "", hexData = "")
        }

        val timestampMs = payload.substring(0, firstStar).trim().toLongOrNull()?.coerceAtLeast(0L)
            ?: return null

        val lastStar = payload.lastIndexOf('*')
        val title: String
        val hexData: String
        if (lastStar == firstStar) {
            title = payload.substring(firstStar + 1)
            hexData = ""
        } else {
            val candidateTail = payload.substring(lastStar + 1).trim()
            if (candidateTail.isEmpty() || isHexString(candidateTail)) {
                title = payload.substring(firstStar + 1, lastStar)
                hexData = candidateTail
            } else {
                // Title contained '*' and had no trailing hex field
                title = payload.substring(firstStar + 1)
                hexData = ""
            }
        }

        return PbfBookmarkEntry(
            index = index,
            timestampMs = timestampMs,
            rawTitle = title,
            hexData = hexData,
            isSkipControl = SkipZoneResolver.isSkipControlTitle(title)
        )
    }

    private fun isHexString(value: String): Boolean {
        for (ch in value) {
            val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            if (!isHex) return false
        }
        return true
    }
}
