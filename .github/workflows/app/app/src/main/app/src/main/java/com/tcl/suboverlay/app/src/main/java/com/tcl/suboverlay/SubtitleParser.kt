package com.tcl.suboverlay

import java.nio.charset.Charset
import java.util.regex.Pattern

data class SubItem(val startMs: Long, val endMs: Long, val text: String)

object SubtitleParser {
    fun decodeBytes(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        return if (utf8.contains('\uFFFD')) {
            String(bytes, Charset.forName("EUC-KR"))
        } else {
            utf8
        }
    }

    fun parse(content: String, fileName: String): List<SubItem> {
        return if (fileName.lowercase().endsWith(".smi")) {
            parseSmi(content)
        } else {
            parseSrt(content)
        }
    }

    private fun parseSrt(content: String): List<SubItem> {
        val list = mutableListOf<SubItem>()
        val blocks = content.replace("\r\n", "\n").split(Regex("\n\\s*\n"))
        val timePattern = Pattern.compile("(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})")

        for (block in blocks) {
            val lines = block.trim().lines()
            if (lines.size < 2) continue
            val timeLineIndex = lines.indexOfFirst { timePattern.matcher(it).find() }
            if (timeLineIndex == -1) continue

            val matcher = timePattern.matcher(lines[timeLineIndex])
            if (matcher.find()) {
                val start = toMs(matcher.group(1), matcher.group(2), matcher.group(3), matcher.group(4))
                val end = toMs(matcher.group(5), matcher.group(6), matcher.group(7), matcher.group(8))
                val text = lines.drop(timeLineIndex + 1).joinToString("\n")
                    .replace(Regex("<[^>]*>"), "").trim()
                if (text.isNotEmpty()) list.add(SubItem(start, end, text))
            }
        }
        return list.sortedBy { it.startMs }
    }

    private fun parseSmi(content: String): List<SubItem> {
        val list = mutableListOf<SubItem>()
        val pattern = Pattern.compile("(?is)<SYNC\\s+Start=(\\d+)[^>]*>(.*?)(?=<SYNC|$)")
        val matcher = pattern.matcher(content)
        val raw = mutableListOf<Pair<Long, String>>()

        while (matcher.find()) {
            val start = matcher.group(1)?.toLongOrNull() ?: continue
            var text = matcher.group(2) ?: ""
            text = text.replace(Regex("(?i)<br\\s*/?>"), "\n")
                .replace(Regex("(?i)&nbsp;"), " ")
                .replace(Regex("<[^>]*>"), "").trim()
            raw.add(start to text)
        }

        for (i in raw.indices) {
            val (start, text) = raw[i]
            val end = if (i + 1 < raw.size) raw[i + 1].first else start + 4000
            if (text.isNotEmpty()) list.add(SubItem(start, end, text))
        }
        return list
    }

    private fun toMs(h: String?, m: String?, s: String?, ms: String?): Long {
        return (h!!.toLong() * 3600 + m!!.toLong() * 60 + s!!.toLong()) * 1000 + ms!!.toLong()
    }
}
