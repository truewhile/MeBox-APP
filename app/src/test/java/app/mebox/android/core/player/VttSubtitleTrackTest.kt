package app.mebox.android.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VttSubtitleTrackTest {

    @Test
    fun `parses cue blocks and ignores identifiers and header`() {
        val track = VttSubtitleTrack.parse(
            """
            WEBVTT

            1
            00:00:01.000 --> 00:00:03.500
            第一条

            2
            00:00:04.000 --> 00:00:05.000
            第二条
            """.trimIndent(),
        )
        assertEquals(2, track.cueCount)
        assertEquals(listOf("第一条"), track.linesAt(1_000))
        assertEquals(listOf("第一条"), track.linesAt(3_499))
        assertEquals(emptyList<String>(), track.linesAt(3_500))
        assertEquals(listOf("第二条"), track.linesAt(4_000))
        assertEquals(emptyList<String>(), track.linesAt(5_000))
    }

    @Test
    fun `accepts srt style and hour-less timestamps`() {
        assertEquals(1_000L, VttSubtitleTrack.parseTimestamp("00:00:01.000"))
        assertEquals(61_500L, VttSubtitleTrack.parseTimestamp("01:01,500"))
        assertEquals(3_510L, VttSubtitleTrack.parseTimestamp("0:00:03.51"))
        assertEquals(62_000L, VttSubtitleTrack.parseTimestamp("1:02"))
        assertEquals(0L, VttSubtitleTrack.parseTimestamp("00:00:00.000"))
        assertEquals(null, VttSubtitleTrack.parseTimestamp("not a time"))
    }

    @Test
    fun `keeps multi-line text and drops inline tags`() {
        val track = VttSubtitleTrack.parse(
            """
            WEBVTT

            00:00:10.000 --> 00:00:12.000
            <i>第一行</i>
            <c.yellow>第二行</c> <00:00:11.000>尾巴
            """.trimIndent(),
        )
        assertEquals(listOf("第一行\n第二行 尾巴"), track.linesAt(10_500))
    }

    @Test
    fun `returns every cue that overlaps the position in file order`() {
        val track = VttSubtitleTrack.parse(
            """
            WEBVTT

            00:00:00.000 --> 00:00:10.000
            顶部注释

            00:00:02.000 --> 00:00:04.000
            对白
            """.trimIndent(),
        )
        assertEquals(listOf("顶部注释", "对白"), track.linesAt(3_000))
        assertEquals(listOf("顶部注释"), track.linesAt(6_000))
        assertEquals(2, track.cuesAt(3_000).size)
        assertTrue(track.cuesAt(11_000).isEmpty())
    }

    @Test
    fun `sorts out of order cues so lookups stay correct`() {
        val track = VttSubtitleTrack.parse(
            """
            WEBVTT

            00:00:09.000 --> 00:00:10.000
            后

            00:00:01.000 --> 00:00:02.000
            前
            """.trimIndent(),
        )
        assertEquals(listOf("前"), track.linesAt(1_500))
        assertEquals(listOf("后"), track.linesAt(9_500))
    }

    @Test
    fun `skips note and style blocks`() {
        val track = VttSubtitleTrack.parse(
            """
            WEBVTT

            NOTE 这是一段注释
            00:00:01.000 --> 00:00:02.000
            注释里的时间码不算 cue

            STYLE
            ::cue { color: yellow }

            00:00:05.000 --> 00:00:06.000
            正片
            """.trimIndent(),
        )
        assertEquals(1, track.cueCount)
        assertEquals(listOf("正片"), track.linesAt(5_500))
        assertEquals(emptyList<String>(), track.linesAt(1_500))
    }

    @Test
    fun `drops malformed cues instead of failing the whole file`() {
        val track = VttSubtitleTrack.parse(
            """
            WEBVTT

            00:00:05.000 --> 00:00:01.000
            结束早于开始

            00:00:06.000 --> 00:00:07.000

            坏时间 --> 00:00:08.000
            无法解析

            00:00:08.000 --> 00:00:09.000
            正常
            """.trimIndent(),
        )
        assertEquals(1, track.cueCount)
        assertEquals(listOf("正常"), track.linesAt(8_500))
    }

    @Test
    fun `stops at the cue cap`() {
        val body = buildString {
            appendLine("WEBVTT")
            appendLine()
            repeat(5) { index ->
                val start = index * 2
                appendLine("00:00:0$start.000 --> 00:00:0${start + 1}.000")
                appendLine("第 $index 条")
                appendLine()
            }
        }
        val track = VttSubtitleTrack.parse(body, maxCues = 3)
        assertEquals(3, track.cueCount)
        assertEquals(listOf("第 2 条"), track.linesAt(4_500))
        assertFalse(track.linesAt(8_500).isNotEmpty())
    }

    @Test
    fun `empty body yields an empty track`() {
        val track = VttSubtitleTrack.parse("")
        assertEquals(0, track.cueCount)
        assertTrue(track.linesAt(0).isEmpty())
        assertTrue(track.cuesAt(0).isEmpty())
    }
}
