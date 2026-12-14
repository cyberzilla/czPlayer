package com.czplayer.core.subtitle

import org.mozilla.universalchardet.UniversalDetector
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

object SubtitleCharsetDetector {

    val SUPPORTED_CHARSETS = listOf(
        "AUTO" to "Deteksi Otomatis",
        "UTF-8" to "UTF-8",
        "WINDOWS-1252" to "Western (Windows-1252)",
        "SHIFT_JIS" to "Japanese (Shift-JIS)",
        "WINDOWS-1256" to "Arabic (Windows-1256)",
        "GB18030" to "Chinese (GB18030)",
        "EUC-KR" to "Korean (EUC-KR)",
        "WINDOWS-1251" to "Cyrillic (Windows-1251)"
    )

    fun detectCharset(bytes: ByteArray): Charset {
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return StandardCharsets.UTF_16LE
            if (b0 == 0xFE && b1 == 0xFF) return StandardCharsets.UTF_16BE
        }
        if (bytes.size >= 3) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            if (b0 == 0xEF && b1 == 0xBB && b2 == 0xBF) return StandardCharsets.UTF_8
        }

        val detector = UniversalDetector(null)
        detector.handleData(bytes, 0, minOf(bytes.size, 32 * 1024))
        detector.dataEnd()
        val detected = detector.detectedCharset
        detector.reset()

        return if (!detected.isNullOrBlank()) {
            runCatching { Charset.forName(detected) }.getOrDefault(StandardCharsets.UTF_8)
        } else {
            StandardCharsets.UTF_8
        }
    }

    fun readSubtitleText(file: File, forcedCharsetName: String? = null): String {
        val bytes = file.readBytes()
        val charset = if (!forcedCharsetName.isNullOrBlank() && forcedCharsetName != "AUTO") {
            runCatching { Charset.forName(forcedCharsetName) }.getOrElse { detectCharset(bytes) }
        } else {
            detectCharset(bytes)
        }
        return String(bytes, charset).removePrefix("\uFEFF")
    }

    fun readSubtitleText(stream: InputStream, forcedCharsetName: String? = null): String {
        val bytes = stream.readBytes()
        val charset = if (!forcedCharsetName.isNullOrBlank() && forcedCharsetName != "AUTO") {
            runCatching { Charset.forName(forcedCharsetName) }.getOrElse { detectCharset(bytes) }
        } else {
            detectCharset(bytes)
        }
        return String(bytes, charset).removePrefix("\uFEFF")
    }
}
