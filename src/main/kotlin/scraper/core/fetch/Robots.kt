package scraper.core.fetch

/** robots.txt parsing and matching (RFC 9309). */
class RobotsRules(private val rules: List<Rule>, val crawlDelaySeconds: Double? = null) {
    data class Rule(val allow: Boolean, val pattern: String) {
        private val regex: Regex = toRegex(pattern)
        val length: Int get() = pattern.length
        fun matches(path: String) = regex.containsMatchIn(path)
    }

    fun isAllowed(pathAndQuery: String): Boolean {
        val path = Robots.normalize(pathAndQuery.ifEmpty { "/" })
        if (path == "/robots.txt") return true
        var best: Rule? = null
        for (r in rules) {
            if (!r.matches(path)) continue
            val b = best
            if (b == null || r.length > b.length || (r.length == b.length && r.allow && !b.allow)) best = r
        }
        return best?.allow ?: true
    }

    companion object {
        val ALLOW_ALL = RobotsRules(emptyList())
        val DISALLOW_ALL = RobotsRules(listOf(Rule(false, "/")))

        private fun toRegex(pattern: String): Regex {
            val anchored = pattern.endsWith("$")
            val body = if (anchored) pattern.dropLast(1) else pattern
            val sb = StringBuilder("^")
            for (part in body.split("*").withIndex()) {
                if (part.index > 0) sb.append(".*")
                if (part.value.isNotEmpty()) sb.append(Regex.escape(part.value))
            }
            if (anchored) sb.append("$")
            return Regex(sb.toString(), RegexOption.DOT_MATCHES_ALL)
        }
    }
}

object Robots {
    const val PRODUCT_TOKEN = "scraper-mcp"
    const val MAX_BYTES = 500 * 1024

    fun parse(text: String, token: String = PRODUCT_TOKEN): RobotsRules {
        data class Group(val agents: MutableList<String> = mutableListOf(), val rules: MutableList<RobotsRules.Rule> = mutableListOf(), var crawlDelay: Double? = null)

        val groups = mutableListOf<Group>()
        var current: Group? = null
        var lastWasAgent = false
        val limited = if (text.length > MAX_BYTES) text.take(MAX_BYTES) else text
        for (raw in limited.lineSequence()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            when (key) {
                "user-agent" -> {
                    if (current == null || !lastWasAgent) {
                        current = Group().also { groups += it }
                    }
                    current.agents += value.lowercase()
                    lastWasAgent = true
                }
                "allow", "disallow" -> {
                    lastWasAgent = false
                    val g = current ?: continue
                    if (value.isEmpty()) continue
                    g.rules += RobotsRules.Rule(key == "allow", normalize(value))
                }
                "crawl-delay" -> {
                    lastWasAgent = false
                    val g = current ?: continue
                    value.toDoubleOrNull()?.takeIf { it >= 0 }?.let { if (g.crawlDelay == null) g.crawlDelay = it }
                }
                else -> lastWasAgent = false
            }
        }
        val t = token.lowercase()
        val specific = groups.filter { g -> g.agents.any { a -> a.substringBefore('/').trim() == t } }
        val chosen = specific.ifEmpty { groups.filter { g -> "*" in g.agents } }
        if (chosen.isEmpty()) return RobotsRules.ALLOW_ALL
        return RobotsRules(chosen.flatMap { it.rules }, chosen.firstNotNullOfOrNull { it.crawlDelay })
    }

    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    /** Normalizes percent-encoding: decodes unreserved chars, upper-cases hex, encodes non-ASCII. */
    fun normalize(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length && s[i + 1].isHex() && s[i + 2].isHex()) {
                val v = s.substring(i + 1, i + 3).toInt(16).toChar()
                if (v in UNRESERVED) sb.append(v) else sb.append('%').append(s.substring(i + 1, i + 3).uppercase())
                i += 3
                continue
            }
            if (c.code > 127) {
                for (b in c.toString().toByteArray(Charsets.UTF_8)) sb.append('%').append("%02X".format(b))
            } else {
                sb.append(c)
            }
            i++
        }
        return sb.toString()
    }

    private fun Char.isHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
