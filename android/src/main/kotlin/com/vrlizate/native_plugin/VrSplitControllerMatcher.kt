package com.vrlizate.native_plugin

/**
 * Pure-Kotlin classifier for verified VRlizate dual-hand Bluetooth controllers
 * (LinYuvo KS31 / KS42 / KS52 and standard Nintendo Switch Joy-Con L + R pairs).
 */
internal object VrSplitControllerMatcher {
    private val ks53Pattern = Regex("\\bks[-_ ]?53\\b", RegexOption.IGNORE_CASE)
    private val ks52Pattern = Regex("\\bks[-_ ]?52\\b", RegexOption.IGNORE_CASE)
    private val ks42Pattern = Regex("\\bks[-_ ]?42\\b", RegexOption.IGNORE_CASE)
    private val ks31Pattern = Regex("\\bks[-_ ]?31\\b", RegexOption.IGNORE_CASE)

    private val leftHandPattern = Regex(
        "(\\(l\\)|\\[l]|\\bleft\\b|\\bizq(?:uierd[oa])?\\b|(?:vrlizate|ks(?:31|42|52|53)|joy[- ]?con|linyuvo)[-_ ]l$)",
        RegexOption.IGNORE_CASE,
    )
    private val rightHandPattern = Regex(
        "(\\(r\\)|\\[r]|\\bright\\b|\\bder(?:ech[oa])?\\b|(?:vrlizate|ks(?:31|42|52|53)|joy[- ]?con|linyuvo)[-_ ]r$)",
        RegexOption.IGNORE_CASE,
    )

    fun matchVerifiedProfileId(name: String?, secondaryName: String? = null): String? {
        val combined = listOfNotNull(name, secondaryName).joinToString(" ").trim()
        if (combined.isEmpty()) return null
        return when {
            ks53Pattern.containsMatchIn(combined) -> "linyuvo_ks53"
            ks52Pattern.containsMatchIn(combined) -> "linyuvo_ks52"
            ks42Pattern.containsMatchIn(combined) -> "linyuvo_ks42"
            ks31Pattern.containsMatchIn(combined) -> "linyuvo_ks31"
            combined.contains("united travel", ignoreCase = true) -> "linyuvo_ks31"
            combined.contains("travel ks", ignoreCase = true) -> "linyuvo_ks31"
            combined.contains("vrlizate", ignoreCase = true) ->
                if (combined.contains("pro", ignoreCase = true)) "linyuvo_ks53" else "linyuvo_ks31"
            combined.contains("linyuvo", ignoreCase = true) -> "linyuvo_ks31"
            else -> null
        }
    }

    fun inferHand(name: String?, vendorId: Int = 0, productId: Int = 0): String? {
        if (vendorId == 0x057E) {
            if (productId == 0x2006) return "left"
            if (productId == 0x2007) return "right"
        }
        val text = name?.trim() ?: return null
        if (text.isEmpty()) return null
        return when {
            leftHandPattern.containsMatchIn(text) -> "left"
            rightHandPattern.containsMatchIn(text) -> "right"
            else -> null
        }
    }
}
