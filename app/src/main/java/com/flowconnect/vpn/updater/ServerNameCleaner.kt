package com.flowconnect.vpn.updater

data class CleanedServerIdentity(
    val cleanName: String,
    val countryCode: String,
    val flagEmoji: String
)

object ServerNameCleaner {

    private data class CountryInfo(
        val code: String,
        val displayName: String,
        val keywords: List<String>
    )

    private val countries = listOf(
        CountryInfo("DE", "Germany", listOf("germany", "deutschland", "frankfurt", "falkenstein", "nuremberg", "berlin", "munich", "آلمان", "فرانکفورت")),
        CountryInfo("NL", "Netherlands", listOf("netherlands", "holland", "amsterdam", "هلند", "آمستردام")),
        CountryInfo("FI", "Finland", listOf("finland", "helsinki", "فنلاند", "هلسینکی")),
        CountryInfo("US", "United States", listOf("united states", "usa", "america", "new york", "dallas", "los angeles", "miami", "chicago", "ashburn", "آمریکا")),
        CountryInfo("GB", "United Kingdom", listOf("united kingdom", "britain", "london", "england", "انگلیس", "لندن")),
        CountryInfo("FR", "France", listOf("france", "paris", "gravelines", "strasbourg", "فرانسه", "پاریس")),
        CountryInfo("TR", "Turkey", listOf("turkey", "turkiye", "istanbul", "ankara", "ترکیه", "استانبول")),
        CountryInfo("SE", "Sweden", listOf("sweden", "stockholm", "سوئد")),
        CountryInfo("CH", "Switzerland", listOf("switzerland", "zurich", "سوئیس")),
        CountryInfo("AT", "Austria", listOf("austria", "vienna", "اتریش")),
        CountryInfo("PL", "Poland", listOf("poland", "warsaw", "لهستان")),
        CountryInfo("IT", "Italy", listOf("italy", "milan", "rome", "ایتالیا")),
        CountryInfo("ES", "Spain", listOf("spain", "madrid", "اسپانیا")),
        CountryInfo("CA", "Canada", listOf("canada", "toronto", "montreal", "کانادا")),
        CountryInfo("AE", "UAE", listOf("uae", "dubai", "emirates", "امارات", "دبی")),
        CountryInfo("SG", "Singapore", listOf("singapore", "سنگاپور")),
        CountryInfo("JP", "Japan", listOf("japan", "tokyo", "ژاپن")),
        CountryInfo("HK", "Hong Kong", listOf("hong kong", "hongkong", "هنگ کنگ")),
        CountryInfo("KR", "South Korea", listOf("korea", "seoul", "کره")),
        CountryInfo("NO", "Norway", listOf("norway", "oslo", "نروژ")),
        CountryInfo("AU", "Australia", listOf("australia", "sydney", "استرالیا")),
        CountryInfo("RU", "Russia", listOf("russia", "moscow", "روسیه")),
        CountryInfo("CZ", "Czechia", listOf("czech", "prague", "چک")),
        CountryInfo("RO", "Romania", listOf("romania", "bucharest", "رومانی")),
        CountryInfo("BG", "Bulgaria", listOf("bulgaria", "sofia", "بلغارستان")),
        CountryInfo("IE", "Ireland", listOf("ireland", "dublin", "ایرلند")),
        CountryInfo("IR", "Iran", listOf("iran", "tehran", "ایران"))
    )

    private val countryByCode = countries.associateBy { it.code }

    private val technicalNoiseRegex = Regex(
        pattern = "(?i)\\b(vless|vmess|trojan|shadowsocks|ss|tcp|udp|ws|websocket|grpc|xhttp|splithttp|httpupgrade|kcp|quic|reality|xtls|vision|tls|none|cdn|cf|ipv4|ipv6|auto|443|8443|2053|2083|2087|2096|8080|80)\\b"
    )

    private val regionalIndicatorRegex = Regex("[\uD83C][\uDDE6-\uDDFF][\uD83C][\uDDE6-\uDDFF]")

    fun clean(rawName: String, fallbackHost: String, index: Int): CleanedServerIdentity {
        val trimmed = rawName.trim()
        val detectedCode = detectCountryCode(trimmed) ?: detectCountryCode(fallbackHost) ?: "UN"
        val flag = if (detectedCode != "UN") countryCodeToFlag(detectedCode) else "\uD83C\uDF10"

        // Strip flag emojis and technical noise to produce a crisp user-facing label
        var cleaned = regionalIndicatorRegex.replace(trimmed, " ")
        cleaned = technicalNoiseRegex.replace(cleaned, " ")
        cleaned = cleaned
            .replace(Regex("[\\[\\](){}|_•·]+"), " ")
            .replace(Regex("\\s*-+\\s*"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // Extract optional trailing/embedded server number like 01, #2, S3
        val numberSuffix = Regex("\\b0?(\\d{1,2})\\b").find(cleaned)?.groupValues?.getOrNull(1)

        val finalName = when {
            cleaned.length in 2..28 -> cleaned
            detectedCode != "UN" -> {
                val base = countryByCode[detectedCode]?.displayName ?: detectedCode
                if (numberSuffix != null) "$base #$numberSuffix" else "$base #${index + 1}"
            }
            else -> "Server #${index + 1}"
        }

        return CleanedServerIdentity(
            cleanName = finalName,
            countryCode = detectedCode,
            flagEmoji = flag
        )
    }

    private fun detectCountryCode(text: String): String? {
        if (text.isBlank()) return null

        // 1. Check embedded flag emoji (regional indicator pair)
        val flagMatch = regionalIndicatorRegex.find(text)?.value
        if (flagMatch != null && flagMatch.length == 4) {
            val first = Character.codePointAt(flagMatch, 0) - 0x1F1E6 + 'A'.code
            val second = Character.codePointAt(flagMatch, 2) - 0x1F1E6 + 'A'.code
            val code = "${first.toChar()}${second.toChar()}"
            if (code.all { it in 'A'..'Z' }) return code
        }

        val lower = text.lowercase()

        // 2. Check full English / Persian / city keywords
        for (country in countries) {
            if (country.keywords.any { lower.contains(it) }) {
                return country.code
            }
        }

        // 3. Check standalone 2-letter ISO code tokens (e.g. "DE-01", "NL 2", "[US]")
        val tokenMatches = Regex("(?<![A-Za-z])([A-Za-z]{2})(?![A-Za-z])").findAll(text)
        for (match in tokenMatches) {
            val candidate = match.groupValues[1].uppercase()
            if (countryByCode.containsKey(candidate)) {
                return candidate
            }
        }

        return null
    }

    fun countryCodeToFlag(countryCode: String): String {
        val upper = countryCode.uppercase()
        if (upper.length != 2 || !upper.all { it in 'A'..'Z' }) return "\uD83C\uDF10"
        val first = Character.toChars(0x1F1E6 + (upper[0].code - 'A'.code))
        val second = Character.toChars(0x1F1E6 + (upper[1].code - 'A'.code))
        return String(first) + String(second)
    }
}
