package com.example.syncad.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SrtSubtitleParserTest {
    private val parser = SrtSubtitleParser()

    @Test
    fun `parses subtitle entries including multiline text`() {
        val srt = """
            1
            00:00:01,000 --> 00:00:03,500
            Hello there.
            General Kenobi.
            
            2
            00:00:04,000 --> 00:00:05,000
            Second line
        """.trimIndent()

        val entries = parser.parse(srt)

        assertEquals(2, entries.size)
        assertEquals(1_000L, entries[0].startMs)
        assertEquals(3_500L, entries[0].endMs)
        assertEquals("Hello there.\nGeneral Kenobi.", entries[0].text)
        assertEquals("Second line", entries[1].text)
    }

    @Test
    fun `skips malformed subtitle blocks`() {
        val srt = """
            1
            invalid timestamp line
            Should be skipped
            
            2
            00:00:02,000 --> 00:00:03,000
            Valid cue
            
            3
            00:00:05,000 --> 00:00:04,000
            Invalid range
        """.trimIndent()

        val entries = parser.parse(srt)

        assertEquals(1, entries.size)
        assertEquals("Valid cue", entries.single().text)
    }

    @Test
    fun `subtitle track returns current subtitle using binary-searchable ordering`() {
        val track = parser.parseTrack(
            """
                2
                00:00:04,000 --> 00:00:06,000
                Second
                
                1
                00:00:01,000 --> 00:00:03,000
                First
                
                3
                00:00:07,500 --> 00:00:09,000
                Third
            """.trimIndent()
        )

        assertEquals("First", track.subtitleAt(2_000L)?.text)
        assertEquals("Second", track.subtitleAt(5_000L)?.text)
        assertEquals("Third", track.subtitleAt(8_000L)?.text)
        assertNull(track.subtitleAt(6_500L))
        assertNull(track.subtitleAt(500L))
        assertNull(track.subtitleAt(10_000L))
    }

    @Test
    fun `supports content without numeric cue identifiers`() {
        val entries = parser.parse(
            """
                00:00:00,500 --> 00:00:01,500
                No index needed
            """.trimIndent()
        )

        assertEquals(1, entries.size)
        assertEquals("No index needed", entries.single().text)
    }

    @Test
    fun `empty content returns no subtitles`() {
        val entries = parser.parse("   \n\n  ")
        assertTrue(entries.isEmpty())
    }
}

