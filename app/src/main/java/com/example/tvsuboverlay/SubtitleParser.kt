package com.example.tvsuboverlay

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

object SubtitleParser {

    fun parseSubtitle(raw: String, fileName: String): List<SubtitleCue> {
        return if (fileName.lowercase().endsWith(".smi")) {
            parseSmi(raw)
        } else {
            parseSrt(raw)
        }
    }

    fun parseSrt(raw: String): List<SubtitleCue> {
        val normalized = raw.replace("\r\n", "\n").replace("\r", "\n").removePrefix("\uFEFF")
        val blocks = normalized.split(Regex("""\n\s*\n+"""))
        val timeRegex = Regex(
            """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
        )

        val cues = mutableListOf<SubtitleCue>()
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotEmpty() }
            if (lines.size < 2) continue

            val timeLineIdx = lines.indexOfFirst { timeRegex.containsMatchIn(it) }
            if (timeLineIdx < 0) continue

            val match = timeRegex.find(lines[timeLineIdx]) ?: continue
            val startMs = toMs(
                match.groupValues[1].toLong(),
                match.groupValues[2].toLong(),
                match.groupValues[3].toLong(),
                match.groupValues[4].padEnd(3, '0').take(3).toLong()
            )
            val endMs = toMs(
                match.groupValues[5].toLong(),
                match.groupValues[6].toLong(),
                match.groupValues[7].toLong(),
                match.groupValues[8].padEnd(3, '0').take(3).toLong()
            )

            val text = lines.drop(timeLineIdx + 1)
                .joinToString("\n")
                .replace(Regex("""<[^>]+>"""), "")
                .trim()

            if (text.isNotEmpty() && endMs >= startMs) {
                cues.add(SubtitleCue(startMs, endMs, text))
            }
        }
        return cues
    }

    fun parseSmi(raw: String): List<SubtitleCue> {
        val syncRegex = Regex(
            """<\s*SYNC[^>]*Start\s*=\s*["']?\s*(\d+)\s*["']?[^>]*>(.*?)(?=(?:<\s*SYNC|</\s*BODY|</\s*SAMI|$))""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )

        val entries = syncRegex.findAll(raw).mapNotNull { match ->
            val startMs = match.groupValues[1].toLongOrNull() ?: return@mapNotNull null
            val block = match.groupValues[2]

            val krccMatch = Regex(
                """<\s*P[^>]*Class\s*=\s*["']?KRCC["']?[^>]*>(.*?)(?=(?:<\s*P\b|</\s*SYNC|$))""",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
            ).find(block)

            val content = krccMatch?.groupValues?.get(1) ?: block
            startMs to cleanSmiHtml(content)
        }.toList()

        if (entries.isEmpty()) return emptyList()

        val cues = mutableListOf<SubtitleCue>()
        for (i in entries.indices) {
            val (startMs, text) = entries[i]
            val nextStart = if (i + 1 < entries.size) entries[i + 1].first else startMs + 4000L
            if (text.isNotBlank() && nextStart > startMs) {
                cues.add(SubtitleCue(startMs = startMs, endMs = nextStart - 1L, text = text))
            }
        }
        return cues
    }

    private fun cleanSmiHtml(html: String): String {
        return html
            .replace(Regex("""<\s*br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), "")
            .replace("&nbsp;", " ", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&lt;", "<", ignoreCase = true)
            .replace("&gt;", ">", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .replace("&#39;", "'", ignoreCase = true)
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." }
            .joinToString("\n")
    }

    private fun toMs(h: Long, m: Long, s: Long, ms: Long): Long =
        ((h * 3600L) + (m * 60L) + s) * 1000L + ms
}
