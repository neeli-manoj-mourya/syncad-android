package com.example.syncad.data

import com.example.syncad.domain.model.SubtitleEntry
import java.io.File

class SrtSubtitleParser {
    fun parse(file: File): List<SubtitleEntry> = parse(file.readText())

    fun parse(srtContent: String): List<SubtitleEntry> {
        if (srtContent.isBlank()) return emptyList()

        return srtContent
            .normalizeLineEndings()
            .split("\n\n")
            .mapNotNull(::parseBlock)
            .sortedBy { it.startMs }
    }

    fun parseTrack(file: File): SubtitleTrack = SubtitleTrack(parse(file))

    fun parseTrack(srtContent: String): SubtitleTrack = SubtitleTrack(parse(srtContent))

    private fun parseBlock(block: String): SubtitleEntry? {
        val lines = block
            .lines()
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }

        if (lines.size < 2) return null

        val timestampLineIndex = if (TIME_SEPARATOR in lines[0]) 0 else 1
        if (timestampLineIndex >= lines.size) return null

        val timestampParts = lines[timestampLineIndex]
            .split(TIME_SEPARATOR)
            .map { it.trim() }

        if (timestampParts.size != 2) return null

        val startMs = parseTimestamp(timestampParts[0]) ?: return null
        val endMs = parseTimestamp(timestampParts[1]) ?: return null
        if (endMs < startMs) return null

        val text = lines
            .drop(timestampLineIndex + 1)
            .joinToString(separator = "\n")
            .trim()

        if (text.isEmpty()) return null

        return SubtitleEntry(
            startMs = startMs,
            endMs = endMs,
            text = text
        )
    }

    private fun parseTimestamp(raw: String): Long? {
        val match = TIMESTAMP_REGEX.matchEntire(raw) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toLongOrNull() ?: return null
        val seconds = match.groupValues[3].toLongOrNull() ?: return null
        val millis = match.groupValues[4].toLongOrNull() ?: return null

        if (minutes !in 0..59 || seconds !in 0..59 || millis !in 0..999) return null

        return hours * 3_600_000L + minutes * 60_000L + seconds * 1_000L + millis
    }

    private fun String.normalizeLineEndings(): String =
        replace("\r\n", "\n").replace('\r', '\n').trim()

    companion object {
        private const val TIME_SEPARATOR = "-->"
        private val TIMESTAMP_REGEX = Regex("""(\d{2,}):(\d{2}):(\d{2}),(\d{3})""")
    }
}

class SubtitleTrack(entries: List<SubtitleEntry>) {
    val entries: List<SubtitleEntry> = entries.sortedBy { it.startMs }

    fun subtitleAt(timestampMs: Long): SubtitleEntry? {
        if (entries.isEmpty()) return null

        val index = entries.binarySearchBy(timestampMs) { it.startMs }
        val candidateIndex = if (index >= 0) index else (-index - 2)
        if (candidateIndex !in entries.indices) return null

        val candidate = entries[candidateIndex]
        return if (timestampMs in candidate.startMs..candidate.endMs) candidate else null
    }
}

