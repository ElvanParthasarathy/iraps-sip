package com.iraparthasarathy.sip

/**
 * BSNL FTTH number normalization rules to avoid 484 Address Incomplete errors.
 */
object IraBsnlDialPlan {
    private val shortCodeRegex = Regex("^(100|108|112|198|1503)$")
    private val serviceRegex = Regex("^(1800|1860)[0-9]+$")
    private val indianMobileRegex = Regex("^(?:\\+91|0091|91)?([6-9][0-9]{9})$")
    private val stdOrNormalizedRegex = Regex("^0[0-9]+$")

    /**
     * Cleans formatting characters and normalizes Indian mobile numbers to leading-0 format
     * required by BSNL FTTH SIP lines while preserving short codes, toll-free, and STD numbers.
     */
    fun normalize(raw: String): String {
        val cleaned = raw
            .trim()
            .replace(Regex("[\\s\\-()]"), "")
        if (cleaned.isEmpty()) return cleaned

        return when {
            shortCodeRegex.matches(cleaned) -> cleaned
            serviceRegex.matches(cleaned) -> cleaned
            indianMobileRegex.matches(cleaned) -> {
                val m = indianMobileRegex.matchEntire(cleaned)!!
                "0${m.groupValues[1]}"
            }
            stdOrNormalizedRegex.matches(cleaned) -> cleaned
            else -> cleaned
        }
    }
}
