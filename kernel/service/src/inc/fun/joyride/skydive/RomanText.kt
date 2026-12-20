package inc.`fun`.joyride.skydive

/** Runtime guard: dictated Hindi/Urdu must be typed as Roman English letters only. */
internal object RomanText {
    fun isRomanOnly(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == '\n'.code || cp == '\r'.code || cp == '\t'.code) continue
            if (cp in 0x20..0x7E) continue
            if (isEmoji(cp)) continue
            return false
        }
        return true
    }

    fun containsNonRomanScript(text: String): Boolean = !isRomanOnly(text)

    private fun isEmoji(cp: Int): Boolean =
        cp in 0x1F300..0x1FAFF ||
            cp in 0x1F600..0x1F64F ||
            cp in 0x2600..0x27BF ||
            cp in 0xFE00..0xFE0F ||
            cp == 0x200D ||
            cp in 0x1F1E6..0x1F1FF
}
