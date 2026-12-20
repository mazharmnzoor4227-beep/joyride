package inc.`fun`.joyride.skydive

import kotlin.math.max
import kotlin.math.min

internal data class InstalledApp(
    val label: String,
    val packageName: String
)

internal data class AppResolution(
    val match: InstalledApp?,
    val score: Int,
    val ambiguous: Boolean,
    val candidates: List<InstalledApp>
)

/**
 * Human-grade launchable app matching with token scoring, alias support,
 * typo tolerance, and ambiguity detection so Sky never opens the wrong app.
 */
internal object AppResolver {
    private val noiseWords = setOf(
        "open", "launch", "start", "app", "application", "please",
        "kholo", "khol", "chalao", "karo", "kardo", "kar", "do", "on", "lagao", "dikhao", "jao"
    )

    private val aliases: Map<String, List<String>> = mapOf(
        "gallery" to listOf("gallery", "photos", "ai gallery", "google photos", "album"),
        "photos" to listOf("photos", "google photos", "ai gallery", "gallery"),
        "files" to listOf("files", "file manager", "my files", "files by google"),
        "file manager" to listOf("file manager", "files", "my files", "files by google"),
        "phone" to listOf("phone", "dialer", "contacts", "truecaller"),
        "dialer" to listOf("phone", "dialer", "truecaller"),
        "messages" to listOf("messages", "messaging", "sms"),
        "browser" to listOf("chrome", "browser", "phoenix", "firefox", "brave", "edge"),
        "play store" to listOf("google play store", "play store", "palm store"),
        "store" to listOf("google play store", "play store", "palm store"),
        "music" to listOf("yt music", "youtube music", "music", "spotify", "boomplay"),
        "calculator" to listOf("calculator", "calc"),
        "calendar" to listOf("calendar", "google calendar"),
        "clock" to listOf("clock", "alarm"),
        "camera" to listOf("camera", "open camera"),
        "mail" to listOf("gmail", "mail", "email", "outlook"),
        "maps" to listOf("maps", "google maps"),
        "notes" to listOf("notes", "keep notes", "notepad", "colornote")
    )

    fun cleanQuery(raw: String): String {
        val tokens = raw.lowercase()
            .replace(Regex("[^a-z0-9\\s+._-]"), " ")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (tokens.size <= 1) return tokens.joinToString(" ")
        val stripped = tokens.filterNot { it in noiseWords }
        return (if (stripped.isNotEmpty()) stripped else tokens).joinToString(" ")
    }

    fun resolve(rawQuery: String, apps: List<InstalledApp>): AppResolution {
        val q = cleanQuery(rawQuery)
        if (q.isEmpty() || apps.isEmpty()) {
            return AppResolution(null, 0, false, emptyList())
        }
        val qCollapsed = collapse(q)
        val qTokens = tokenize(q)

        val scored = apps.mapNotNull { app ->
            val s = scoreCandidate(q, qCollapsed, qTokens, app)
            if (s > 0) ScoredApp(app, s) else null
        }.sortedWith(
            compareByDescending<ScoredApp> { it.score }
                .thenBy { it.app.label.length }
                .thenBy { it.app.label.lowercase() }
        )

        if (scored.isEmpty()) {
            return AppResolution(null, 0, false, emptyList())
        }

        val top = scored.first()
        val uniqueCandidates = scored.distinctBy { it.app.packageName }.take(5).map { it.app }
        val second = scored.firstOrNull { it.app.packageName != top.app.packageName }
        val ambiguous = second != null &&
            top.score < 950 &&
            second.score >= 700 &&
            (top.score - second.score) <= 20 &&
            !top.app.label.equals(q, ignoreCase = true)

        return AppResolution(
            match = top.app,
            score = top.score,
            ambiguous = ambiguous,
            candidates = uniqueCandidates
        )
    }

    fun filterApps(rawFilter: String?, apps: List<InstalledApp>, limit: Int = 80): List<InstalledApp> {
        val unique = apps.distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
        val filter = cleanQuery(rawFilter.orEmpty())
        if (filter.isEmpty()) return unique.take(limit)

        val qCollapsed = collapse(filter)
        val qTokens = tokenize(filter)
        val matching = unique.mapNotNull { app ->
            val s = scoreCandidate(filter, qCollapsed, qTokens, app)
            if (s >= 450) app to s else null
        }.sortedWith(compareByDescending<Pair<InstalledApp, Int>> { it.second }.thenBy { it.first.label.lowercase() })
            .map { it.first }
        return matching.take(limit)
    }

    private fun scoreCandidate(
        q: String,
        qCollapsed: String,
        qTokens: List<String>,
        app: InstalledApp
    ): Int {
        val labelNorm = app.label.lowercase().replace(Regex("\\s+"), " ").trim()
        val labelCollapsed = collapse(labelNorm)
        val labelTokens = tokenize(labelNorm)
        val pkgLower = app.packageName.lowercase()

        if (labelNorm == q) return 1000
        if (qCollapsed.isNotEmpty() && labelCollapsed == qCollapsed) return 960
        if (qTokens.isNotEmpty() && labelTokens == qTokens) return 940

        if (labelNorm.startsWith("$q ")) {
            return (900 - (labelNorm.length - q.length).coerceAtMost(60)).coerceAtLeast(830)
        }
        if (labelNorm.startsWith(q) && (q.length >= 3 || labelNorm.length == q.length)) {
            return (870 - (labelNorm.length - q.length).coerceAtMost(60)).coerceAtLeast(800)
        }

        if (qTokens.isNotEmpty() && qTokens.all { qt -> labelTokens.any { it == qt || (qt.length >= 3 && it.startsWith(qt)) } }) {
            val extraTokens = (labelTokens.size - qTokens.size).coerceAtLeast(0)
            return (820 - extraTokens * 25).coerceAtLeast(700)
        }

        if (qCollapsed.length >= 3 && labelCollapsed.contains(qCollapsed)) {
            val lenDiff = (labelCollapsed.length - qCollapsed.length).coerceAtMost(40)
            return 760 - lenDiff
        }

        val pkgParts = pkgLower.split('.').filter { it.length >= 3 && it !in setOf("com", "org", "net", "app", "android", "google") }
        if (pkgLower == q || (qCollapsed.length >= 3 && pkgParts.any { it == qCollapsed })) {
            return 750
        }

        val aliasTargets = aliases[q]
        if (aliasTargets != null) {
            val idx = aliasTargets.indexOfFirst { it == labelNorm }
            if (idx >= 0) return (745 - idx * 10).coerceAtLeast(680)
            val prefixIdx = aliasTargets.indexOfFirst { target -> labelTokens.contains(target) }
            if (prefixIdx >= 0) return (715 - prefixIdx * 10).coerceAtLeast(650)
        }

        if (labelTokens.isNotEmpty() && labelTokens.all { it.length >= 3 } && q.contains(" ")) {
            val matchedTokens = labelTokens.count { lt -> qTokens.contains(lt) }
            if (matchedTokens == labelTokens.size && matchedTokens > 0) return 660
        }

        if (qCollapsed.length >= 4 && labelCollapsed.length >= 3) {
            val dist = levenshtein(qCollapsed, labelCollapsed)
            val maxLen = max(qCollapsed.length, labelCollapsed.length)
            val sim = 1.0 - (dist.toDouble() / maxLen)
            if (sim >= 0.72) {
                return 480 + (sim * 120).toInt()
            }
        }
        return 0
    }

    private fun collapse(s: String): String = s.replace(Regex("[^a-z0-9]"), "")

    private fun tokenize(s: String): List<String> =
        s.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = min(min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }

    private data class ScoredApp(val app: InstalledApp, val score: Int)
}
