package inc.`fun`.joyride.skydive

/**
 * Content-based sensitive-screen detection. Never uses a package-name blocklist.
 * Normal WhatsApp / messenger chat lists and chat threads are not sensitive.
 */
internal object SensitiveScreen {
    data class Field(
        val password: Boolean,
        val inputType: Int,
        val hint: String = "",
        val description: String = "",
        val resourceId: String = "",
        val maxLength: Int = -1,
        val visible: Boolean = true
    )

    private val otpHints = listOf(
        "otp", "one time", "one-time", "verification code", "verify code",
        "sms code", "auth code", "2fa", "two factor", "passcode"
    )
    private val pinHints = listOf("pin", "upi pin", "atm pin", "card pin", "mpin", "m-pin")
    private val paymentHints = listOf(
        "upi pin", "enter pin", "atm pin", "card pin", "cvv", "payment pin",
        "transaction pin", "confirm payment", "pay now"
    )

    fun isSensitive(fields: List<Field>, visibleLabels: List<String> = emptyList()): Boolean {
        val labels = visibleLabels.joinToString(" ").lowercase()
        for (field in fields) {
            if (!field.visible) continue
            if (field.password || isPasswordType(field.inputType)) return true
            if (isOtpOrPinField(field, labels)) return true
        }
        if (looksLikePaymentPinScreen(labels, fields)) return true
        return false
    }

    fun isPasswordType(type: Int): Boolean {
        val variation = type and 0x00000ff0
        val cls = type and 0x0000000f
        // TYPE_TEXT_VARIATION_PASSWORD / VISIBLE_PASSWORD / WEB_PASSWORD
        if (cls == 0x1 && (variation == 0x80 || variation == 0x90 || variation == 0xe0)) return true
        // TYPE_NUMBER_VARIATION_PASSWORD
        if (cls == 0x2 && variation == 0x10) return true
        return false
    }

    private fun fieldText(field: Field): String =
        "${field.hint} ${field.description} ${field.resourceId}".lowercase()

    private fun isOtpOrPinField(field: Field, labels: String): Boolean {
        val meta = fieldText(field)
        if (otpHints.any { it in meta } || pinHints.any { token ->
                meta.split(Regex("[^a-z0-9]+")).any { it == token }
            }
        ) return true
        val numeric = (field.inputType and 0x0000000f) == 0x2
        val shortCode = field.maxLength in 4..8
        if (numeric && shortCode && (otpHints.any { it in labels } || pinHints.any { it in labels })) {
            return true
        }
        return false
    }

    private fun looksLikePaymentPinScreen(labels: String, fields: List<Field>): Boolean {
        if (paymentHints.none { it in labels }) return false
        return fields.any { it.visible && (it.password || isPasswordType(it.inputType) || (it.inputType and 0xf) == 0x2) }
    }
}
