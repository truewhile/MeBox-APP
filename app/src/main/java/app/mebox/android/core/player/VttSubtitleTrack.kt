package app.mebox.android.core.player

import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi

/**
 * 外挂字幕（WebVTT）的时间轴：只保留「开始 / 结束 / 文本」三列。
 *
 * 系统内核不再把外挂字幕交给 `MediaItem.SubtitleConfiguration`。Media3 的
 * `SubtitleExtractor` 会把整份字幕一次性解析成 cue，再把每组 cue 用
 * `CueEncoder` 编码成 Bundle/Parcel 字节数组留在内存里备查，播放线程的
 * `TextRenderer` 再把它们解码回 `Cue`；同一份字幕在 Java 堆里同时存在两三份，
 * 番剧的逐句/特效字幕条数一多就会把 256MB 的堆顶穿（2026-12-02 日志里
 * OOM 直接落在 `TextRenderer.readAndDecodeCuesWithTiming → Cue.fromBundle`）。
 *
 * 这里一次解析成三条紧凑数组，按播放位置二分查找当前行，堆里只有一个文本副本，
 * 与 LibVLC 让 libass 自己解析本地文件的内存模型一致。
 */
@OptIn(UnstableApi::class)
internal class VttSubtitleTrack private constructor(
    private val startsMs: LongArray,
    private val endsMs: LongArray,
    private val texts: Array<String>,
    /** 本文件里最长的一条 cue，用来决定向前回溯多远。 */
    private val longestCueMs: Long,
) {
    val cueCount: Int get() = startsMs.size

    /** [positionMs] 时刻应显示的字幕行，按文件里的先后顺序；没有则返回空。 */
    fun linesAt(positionMs: Long): List<String> {
        if (texts.isEmpty()) return emptyList()
        // 最后一条 start <= position 的下标；之前的最早也不会早于 position - longest。
        var index = firstStartAfter(positionMs) - 1
        if (index < 0) return emptyList()
        val earliest = positionMs - longestCueMs
        var lines: MutableList<String>? = null
        while (index >= 0 && startsMs[index] >= earliest) {
            if (endsMs[index] > positionMs) {
                val target = lines ?: ArrayList<String>(2).also { lines = it }
                // 回溯是从后往前的，插到最前面才符合原文顺序。
                target.add(0, texts[index])
            }
            index--
        }
        return lines ?: emptyList()
    }

    /** 当前应显示的字幕 cue；多条同时显示时交给 `SubtitleView` 正常排版。 */
    fun cuesAt(positionMs: Long): List<Cue> {
        val lines = linesAt(positionMs)
        if (lines.isEmpty()) return emptyList()
        return lines.map { line -> Cue.Builder().setText(line).build() }
    }

    /** 第一个 `startsMs[index] > positionMs` 的下标；全部不晚于它时返回 size。 */
    private fun firstStartAfter(positionMs: Long): Int {
        var low = 0
        var high = startsMs.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (startsMs[mid] <= positionMs) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low
    }

    companion object {
        /**
         * 单条字幕最多解析多少条 cue。
         *
         * 服务端已经把 ASS 压平成纯文本 VTT，正常一集番剧在几千条量级；这个上限
         * 只用来挡住畸形的超大文件，宁可少显示后半段也不能再闪退。
         */
        const val MAX_CUES = 20_000

        /** 解析 WebVTT 正文；无法识别的块直接跳过，不抛异常。 */
        fun parse(body: String, maxCues: Int = MAX_CUES): VttSubtitleTrack {
            val text = body.removePrefix("\uFEFF")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
            val lines = text.split('\n')
            val starts = ArrayList<Long>(512)
            val ends = ArrayList<Long>(512)
            val cues = ArrayList<String>(512)
            var longest = 0L
            var index = 0
            while (index < lines.size && cues.size < maxCues) {
                val line = lines[index]
                val trimmed = line.trim()
                if (trimmed.isEmpty()) {
                    index++
                    continue
                }
                // NOTE / STYLE / REGION 块整块跳过：里面可能带有时间码样式的注释文本。
                if (trimmed.startsWith("NOTE") || trimmed == "STYLE" || trimmed == "REGION") {
                    while (index < lines.size && lines[index].isNotBlank()) index++
                    continue
                }
                val arrow = line.indexOf("-->")
                if (arrow < 0) {
                    // 第一行是 WEBVTT 头，其它是 cue 的标识行。
                    index++
                    continue
                }
                val start = parseTimestamp(line.substring(0, arrow))
                val end = parseTimestamp(
                    line.substring(arrow + 3).trim().substringBefore(' ').substringBefore('\t'),
                )
                index++
                val builder = StringBuilder()
                while (index < lines.size && lines[index].isNotBlank()) {
                    if (builder.isNotEmpty()) builder.append('\n')
                    builder.append(stripTags(lines[index]))
                    index++
                }
                if (start == null || end == null || end <= start || builder.isEmpty()) continue
                starts += start
                ends += end
                cues += builder.toString()
                val duration = end - start
                if (duration > longest) longest = duration
            }
            return build(starts, ends, cues, longest)
        }

        private fun build(
            starts: MutableList<Long>,
            ends: MutableList<Long>,
            cues: MutableList<String>,
            longestCueMs: Long,
        ): VttSubtitleTrack {
            if (starts.isEmpty()) {
                return VttSubtitleTrack(LongArray(0), LongArray(0), emptyArray(), 0L)
            }
            val order = starts.indices.sortedWith(compareBy({ starts[it] }, { ends[it] }))
            val sortedStarts = LongArray(order.size) { starts[order[it]] }
            val sortedEnds = LongArray(order.size) { ends[order[it]] }
            val sortedTexts = Array(order.size) { cues[order[it]] }
            return VttSubtitleTrack(
                startsMs = sortedStarts,
                endsMs = sortedEnds,
                texts = sortedTexts,
                longestCueMs = longestCueMs,
            )
        }

        /**
         * 解析 `[hh:]mm:ss.mmm`。服务端 `assToVTT` 已经补齐了毫秒，这里再兼容
         * SRT 的逗号小数点、缺省小时段和两位小数，避免整条字幕被整体丢弃。
         */
        internal fun parseTimestamp(raw: String): Long? {
            val token = raw.trim().replace(',', '.')
            if (token.isEmpty()) return null
            val parts = token.split(':')
            if (parts.size !in 2..3) return null
            val hours = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
            val minutes = parts[parts.size - 2].toLongOrNull() ?: return null
            val secondToken = parts[parts.size - 1]
            val seconds = secondToken.substringBefore('.').toLongOrNull() ?: return null
            val fraction = secondToken.substringAfter('.', "")
            val millis = when {
                fraction.isEmpty() -> 0L
                fraction.length == 1 -> fraction.toLongOrNull()?.times(100) ?: return null
                fraction.length == 2 -> fraction.toLongOrNull()?.times(10) ?: return null
                else -> fraction.take(3).toLongOrNull() ?: return null
            }
            return ((hours * 3600) + (minutes * 60) + seconds) * 1000 + millis
        }

        /** 去掉 `<i>`、`<c.yellow>`、`<00:00:01.000>` 这类行内标签，只留纯文本。 */
        internal fun stripTags(line: String): String {
            if (line.indexOf('<') < 0) return line
            val out = StringBuilder(line.length)
            var index = 0
            while (index < line.length) {
                val char = line[index]
                if (char == '<') {
                    val close = line.indexOf('>', index + 1)
                    if (close < 0) {
                        out.append(line, index, line.length)
                        break
                    }
                    index = close + 1
                    continue
                }
                out.append(char)
                index++
            }
            return out.toString()
        }
    }
}
