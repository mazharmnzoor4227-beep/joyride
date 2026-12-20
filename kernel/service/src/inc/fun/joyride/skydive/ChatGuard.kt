package inc.`fun`.joyride.skydive

/**
 * Exact-chat verification. A send is allowed only when the named chat title is
 * visible on the current screen.
 */
internal object ChatGuard {
    fun normalize(value: String): String =
        value.lowercase().replace(Regex("\\s+"), " ").trim()

    fun titleVisible(expected: String, visibleLabels: List<String>): Boolean {
        val needle = normalize(expected)
        if (needle.isEmpty()) return false
        return visibleLabels.any { label ->
            val hay = normalize(label)
            hay == needle || hay.startsWith("$needle ") || hay.endsWith(" $needle")
        }
    }

    fun looksLikeMessenger(packageName: String, labels: List<String>): Boolean {
        val pkg = packageName.lowercase()
        if (pkg.contains("whatsapp") || pkg.contains("telegram") || pkg.contains("messenger") ||
            pkg.contains("orca") || pkg.contains("messaging") || pkg.contains("sms")
        ) return true
        val joined = labels.joinToString(" ").lowercase()
        return "type a message" in joined || "message" in joined && "send" in joined
    }
}
