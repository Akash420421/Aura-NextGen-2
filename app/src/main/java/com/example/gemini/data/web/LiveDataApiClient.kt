package com.example.gemini.data.web

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Pure-Kotlin Zero-Key Live Data client backed by verified `Auth: No` HTTPS APIs from
 * `public-apis/public-apis` (Open-Meteo, Nominatim, Frankfurter, Currency-api CDN, CoinGecko,
 * CoinPaprika, Free Dictionary, Datamuse, Wikipedia REST, arXiv, Razorpay IFSC, MFAPI India,
 * PostalPinCode India, Google OSV, npm Registry, Iconify, USGS Earthquakes, TheMealDB,
 * OpenFoodFacts, Nager.Date, JokeAPI, Spaceflight News, and Radio Browser).
 *
 * Designed with short-TTL caching, bounded reads, and an injectable [HttpFetcher] so all
 * parsers, normalizers, and fallbacks execute deterministically in JVM unit tests without Android stubs.
 */
object LiveDataApiClient {

    data class LiveLookupResult(
        val ok: Boolean,
        val category: String,
        val title: String,
        val summary: String,
        val sourceName: String,
        val sourceUrl: String,
        val cached: Boolean = false
    )

    fun interface HttpFetcher {
        /** Performs an HTTP GET (when [postJsonBody] is null) or POST JSON request, returning body or null on error. */
        fun fetch(url: String, postJsonBody: String?, headers: Map<String, String>): String?
    }

    private data class CacheEntry(
        val result: LiveLookupResult,
        val expiresAtMs: Long
    )

    private const val USER_AGENT = "AuraAI-Android/2.4 (contact: aura-app@local)"
    private const val MAX_RESPONSE_BYTES = 512 * 1024

    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val defaultHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val defaultFetcher = HttpFetcher { url, postJsonBody, headers ->
        runCatching {
            val builder = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json, application/atom+xml, text/plain, */*")
            headers.forEach { (k, v) -> builder.header(k, v) }
            if (postJsonBody != null) {
                builder.post(postJsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            } else {
                builder.get()
            }
            defaultHttpClient.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val stream = resp.body?.byteStream() ?: return@runCatching null
                val buf = ByteArray(MAX_RESPONSE_BYTES)
                var total = 0
                while (total < buf.size) {
                    val read = stream.read(buf, total, buf.size - total)
                    if (read <= 0) break
                    total += read
                }
                String(buf, 0, total, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private val cache = ConcurrentHashMap<String, CacheEntry>()

    internal fun clearCache() {
        cache.clear()
    }

    private fun enc(value: String): String =
        runCatching { URLEncoder.encode(value.trim(), "UTF-8") }.getOrDefault(value.trim())

    private fun cachedGet(
        key: String,
        ttlMs: Long,
        fetcher: HttpFetcher,
        nowMs: Long = System.currentTimeMillis(),
        compute: (HttpFetcher) -> LiveLookupResult
    ): LiveLookupResult {
        if (fetcher === defaultFetcher && ttlMs > 0L) {
            val hit = cache[key]
            if (hit != null && hit.expiresAtMs > nowMs) {
                return hit.result.copy(cached = true)
            }
        }
        val res = compute(fetcher)
        if (res.ok && fetcher === defaultFetcher && ttlMs > 0L) {
            if (cache.size > 200) cache.clear()
            cache[key] = CacheEntry(res, nowMs + ttlMs)
        }
        return res
    }

    /** Unified dispatcher for Voice (`live_data_lookup`) and MCP callers. */
    suspend fun dispatch(
        category: String,
        query: String,
        amount: Double = 1.0,
        from: String = "",
        to: String = "",
        ecosystem: String = "",
        version: String = "",
        countryCode: String = "US",
        year: Int? = null,
        days: Int = 3,
        fetcher: HttpFetcher = defaultFetcher
    ): LiveLookupResult = withContext(Dispatchers.IO) {
        val cat = category.trim().lowercase(Locale.ROOT)
        val q = query.trim()
        when (cat) {
            "weather", "aqi", "forecast" -> weatherAndAqi(q.ifBlank { "New Delhi" }, days = days, fetcher = fetcher)
            "currency", "fx", "exchange" -> {
                if (from.isNotBlank() && to.isNotBlank()) {
                    convertCurrency(amount, from, to, fetcher = fetcher)
                } else {
                    convertCurrencyFromQuery(q, fallbackAmount = amount, fetcher = fetcher)
                }
            }
            "crypto", "coin" -> cryptoPrice(q.ifBlank { "bitcoin" }, fetcher = fetcher)
            "dictionary", "define", "word", "synonyms" -> defineWord(q, fetcher = fetcher)
            "wikipedia", "wiki" -> wikipediaSummary(q, fetcher = fetcher)
            "arxiv", "paper", "research" -> searchArxiv(q, fetcher = fetcher)
            "ifsc" -> lookupIfsc(q, fetcher = fetcher)
            "mutual_fund", "mf", "nav" -> lookupMutualFund(q, fetcher = fetcher)
            "pincode", "pin" -> lookupPincode(q, fetcher = fetcher)
            "india" -> dispatchIndiaSmart(q, fetcher = fetcher)
            "osv", "cve", "vulnerability", "security" -> checkPackageVulnerabilities(ecosystem, q, version, fetcher = fetcher)
            "npm", "package" -> npmPackageInfo(q, fetcher = fetcher)
            "icons", "iconify" -> searchIcons(q, fetcher = fetcher)
            "earthquake", "earthquakes" -> earthquakes(fetcher = fetcher)
            "recipe", "meal", "cook" -> searchRecipe(q, fetcher = fetcher)
            "food", "nutrition", "calories" -> foodNutrition(q, fetcher = fetcher)
            "holidays", "holiday" -> publicHolidays(countryCode.ifBlank { q.ifBlank { "US" } }, year, fetcher = fetcher)
            "space", "space_news" -> spaceNews(fetcher = fetcher)
            "joke" -> programmingJoke(q.ifBlank { "Programming" }, fetcher = fetcher)
            "radio" -> radioStations(q.ifBlank { "IN" }, fetcher = fetcher)
            else -> LiveLookupResult(
                ok = false,
                category = cat,
                title = "Unsupported category",
                summary = "Unknown live data category '$category'. Supported: weather, currency, crypto, dictionary, wikipedia, arxiv, ifsc, mutual_fund, pincode, osv, npm, icons, earthquakes, recipe, food, holidays, space, joke, radio.",
                sourceName = "Aura LiveData",
                sourceUrl = ""
            )
        }
    }

    // -------------------------------------------------------------------------
    // 1. Weather + AQI (Open-Meteo + Nominatim)
    // -------------------------------------------------------------------------

    fun weatherAndAqi(
        locationQuery: String,
        days: Int = 3,
        fetcher: HttpFetcher = defaultFetcher
    ): LiveLookupResult {
        val clean = locationQuery.trim().ifBlank { "New Delhi" }
        val clampedDays = days.coerceIn(1, 7)
        return cachedGet("weather:${clean.lowercase(Locale.ROOT)}:$clampedDays", 10 * 60_000L, fetcher) { http ->
            val resolved = resolveCoordinates(clean, http)
                ?: return@cachedGet LiveLookupResult(
                    ok = false,
                    category = "weather",
                    title = "Weather unavailable",
                    summary = "Could not find location coordinates for '$clean'.",
                    sourceName = "Open-Meteo",
                    sourceUrl = "https://open-meteo.com/"
                )
            val (lat, lon, displayLoc) = resolved
            val forecastUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&forecast_days=$clampedDays&timezone=auto"
            val forecastRaw = http.fetch(forecastUrl, null, emptyMap())
                ?: return@cachedGet LiveLookupResult(
                    ok = false,
                    category = "weather",
                    title = "Weather unavailable",
                    summary = "Failed to fetch live weather forecast for $displayLoc.",
                    sourceName = "Open-Meteo",
                    sourceUrl = "https://open-meteo.com/"
                )

            val root = parseObj(forecastRaw) ?: return@cachedGet parseFail("weather", "Open-Meteo", "https://open-meteo.com/")
            val cur = root.obj("current")
            val temp = cur?.dbl("temperature_2m")
            val feels = cur?.dbl("apparent_temperature")
            val humidity = cur?.intVal("relative_humidity_2m")
            val wind = cur?.dbl("wind_speed_10m")
            val precip = cur?.dbl("precipitation")
            val code = cur?.intVal("weather_code")
            val timeStr = cur?.str("time").orEmpty()

            val aqiUrl = "https://air-quality-api.open-meteo.com/v1/air-quality?latitude=$lat&longitude=$lon&current=us_aqi,pm2_5"
            val aqiObj = http.fetch(aqiUrl, null, emptyMap())?.let(::parseObj)?.obj("current")
            val usAqi = aqiObj?.intVal("us_aqi")
            val pm25 = aqiObj?.dbl("pm2_5")

            val daily = root.obj("daily")
            val dates = daily?.arr("time").orEmpty()
            val maxT = daily?.arr("temperature_2m_max").orEmpty()
            val minT = daily?.arr("temperature_2m_min").orEmpty()
            val rainPct = daily?.arr("precipitation_probability_max").orEmpty()
            val dCodes = daily?.arr("weather_code").orEmpty()

            val sb = StringBuilder()
            sb.append("$displayLoc ($timeStr): ${wmoWeatherText(code)}, ${formatNum(temp)}°C")
            if (feels != null) sb.append(" (feels ${formatNum(feels)}°C)")
            if (humidity != null) sb.append(", Humidity $humidity%")
            if (wind != null) sb.append(", Wind ${formatNum(wind)} km/h")
            if (precip != null && precip > 0.0) sb.append(", Rain ${formatNum(precip)} mm")
            if (usAqi != null || pm25 != null) {
                sb.append("\nAir Quality: US AQI ${usAqi ?: "?"} (${aqiCategory(usAqi)}), PM2.5 ${pm25?.let(::formatNum) ?: "?"} µg/m³")
            }
            if (dates.isNotEmpty()) {
                sb.append("\nForecast:")
                for (i in 0 until minOf(clampedDays, dates.size)) {
                    val d = dates[i].strVal() ?: continue
                    val hi = maxT.getOrNull(i)?.dblVal()?.let(::formatNum) ?: "?"
                    val lo = minT.getOrNull(i)?.dblVal()?.let(::formatNum) ?: "?"
                    val rp = rainPct.getOrNull(i)?.intVal()
                    val wc = wmoWeatherText(dCodes.getOrNull(i)?.intVal())
                    sb.append("\n• $d: $wc, $lo–$hi°C")
                    if (rp != null) sb.append(" (rain $rp%)")
                }
            }

            LiveLookupResult(
                ok = true,
                category = "weather",
                title = "Live Weather · $displayLoc",
                summary = sb.toString(),
                sourceName = "Open-Meteo",
                sourceUrl = "https://open-meteo.com/"
            )
        }
    }

    private fun resolveCoordinates(query: String, fetcher: HttpFetcher): Triple<Double, Double, String>? {
        val coordMatch = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*$""").matchEntire(query)
        if (coordMatch != null) {
            val lat = coordMatch.groupValues[1].toDoubleOrNull()
            val lon = coordMatch.groupValues[2].toDoubleOrNull()
            if (lat != null && lon != null) return Triple(lat, lon, "$lat,$lon")
        }
        val raw = fetcher.fetch(
            "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=${enc(query)}",
            null,
            mapOf("User-Agent" to USER_AGENT)
        ) ?: return null
        val arr = parseArr(raw) ?: return null
        val first = arr.firstOrNull() as? JsonObject ?: return null
        val lat = first.str("lat")?.toDoubleOrNull() ?: return null
        val lon = first.str("lon")?.toDoubleOrNull() ?: return null
        val name = first.str("display_name")?.split(",")?.take(2)?.joinToString(",")?.trim().orEmpty()
        return Triple(lat, lon, name.ifBlank { query })
    }

    internal fun wmoWeatherText(code: Int?): String = when (code) {
        0 -> "Clear sky"
        1, 2, 3 -> "Partly cloudy"
        45, 48 -> "Foggy"
        51, 53, 55, 56, 57 -> "Drizzle"
        61, 63, 65, 66, 67 -> "Rain"
        71, 73, 75, 77 -> "Snow"
        80, 81, 82 -> "Rain showers"
        85, 86 -> "Snow showers"
        95, 96, 99 -> "Thunderstorm"
        else -> "Weather update"
    }

    private fun aqiCategory(aqi: Int?): String = when {
        aqi == null -> "Unknown"
        aqi <= 50 -> "Good"
        aqi <= 100 -> "Moderate"
        aqi <= 150 -> "Sensitive groups"
        aqi <= 200 -> "Unhealthy"
        aqi <= 300 -> "Very Unhealthy"
        else -> "Hazardous"
    }

    // -------------------------------------------------------------------------
    // 2. Currency Converter (Frankfurter + Currency-api CDN fallback)
    // -------------------------------------------------------------------------

    fun convertCurrencyFromQuery(
        query: String,
        fallbackAmount: Double = 1.0,
        fetcher: HttpFetcher = defaultFetcher
    ): LiveLookupResult {
        val m = Regex("""(?i)(\d+(?:\.\d+)?)?\s*([A-Za-z]{3})\s*(?:to|in|into|me|mein|=)?\s*([A-Za-z]{3})""").find(query)
        val amt = m?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: fallbackAmount
        val from = m?.groupValues?.getOrNull(2)?.ifBlank { null } ?: "USD"
        val to = m?.groupValues?.getOrNull(3)?.ifBlank { null } ?: "INR"
        return convertCurrency(amt, from, to, fetcher)
    }

    fun convertCurrency(
        amount: Double,
        fromCurrency: String,
        toCurrency: String,
        fetcher: HttpFetcher = defaultFetcher
    ): LiveLookupResult {
        val safeAmt = if (amount > 0.0 && amount.isFinite()) amount else 1.0
        val from = fromCurrency.trim().uppercase(Locale.ROOT)
        val to = toCurrency.trim().uppercase(Locale.ROOT)
        if (from.length !in 3..5 || to.length !in 3..5) {
            return LiveLookupResult(false, "currency", "Invalid currency", "Provide valid 3-letter currency codes (e.g. USD, INR, AED, EUR).", "Frankfurter", "https://frankfurter.dev")
        }
        return cachedGet("fx:$from:$to:$safeAmt", 15 * 60_000L, fetcher) { http ->
            if (from == to) {
                return@cachedGet LiveLookupResult(
                    ok = true,
                    category = "currency",
                    title = "$from → $to",
                    summary = "${formatNum(safeAmt)} $from = ${formatNum(safeAmt)} $to (1:1)",
                    sourceName = "Frankfurter",
                    sourceUrl = "https://frankfurter.dev"
                )
            }
            // Primary: Frankfurter (ECB daily rates)
            val frankUrl = "https://api.frankfurter.dev/v1/latest?base=${enc(from)}&symbols=${enc(to)}"
            val frankObj = http.fetch(frankUrl, null, emptyMap())?.let(::parseObj)
            val frankRate = frankObj?.obj("rates")?.dbl(to)
            val frankDate = frankObj?.str("date").orEmpty()
            if (frankRate != null && frankRate > 0.0) {
                val converted = safeAmt * frankRate
                return@cachedGet LiveLookupResult(
                    ok = true,
                    category = "currency",
                    title = "$from → $to Exchange Rate",
                    summary = "${formatNum(safeAmt)} $from = ${formatMoney(converted)} $to (1 $from = ${formatRate(frankRate)} $to, date $frankDate)",
                    sourceName = "Frankfurter",
                    sourceUrl = "https://frankfurter.dev"
                )
            }

            // Fallback: @fawazahmed0/currency-api CDN (covers AED, PKR, NPR, BDT, SAR, LKR, 150+ currencies)
            val fLower = from.lowercase(Locale.ROOT)
            val tLower = to.lowercase(Locale.ROOT)
            val cdnUrl = "https://cdn.jsdelivr.net/npm/@fawazahmed0/currency-api@latest/v1/currencies/$fLower.json"
            val cdnObj = http.fetch(cdnUrl, null, emptyMap())?.let(::parseObj)
            val cdnRate = cdnObj?.obj(fLower)?.dbl(tLower)
            val cdnDate = cdnObj?.str("date").orEmpty()
            if (cdnRate != null && cdnRate > 0.0) {
                val converted = safeAmt * cdnRate
                return@cachedGet LiveLookupResult(
                    ok = true,
                    category = "currency",
                    title = "$from → $to Exchange Rate",
                    summary = "${formatNum(safeAmt)} $from = ${formatMoney(converted)} $to (1 $from = ${formatRate(cdnRate)} $to, date $cdnDate)",
                    sourceName = "Currency-api",
                    sourceUrl = "https://github.com/fawazahmed0/currency-api"
                )
            }

            LiveLookupResult(
                ok = false,
                category = "currency",
                title = "Currency rate unavailable",
                summary = "Could not fetch exchange rate for $from to $to.",
                sourceName = "Frankfurter / Currency-api",
                sourceUrl = "https://frankfurter.dev"
            )
        }
    }

    // -------------------------------------------------------------------------
    // 3. Real-Time Crypto Prices (CoinGecko + CoinPaprika)
    // -------------------------------------------------------------------------

    private val CRYPTO_ALIASES = mapOf(
        "btc" to ("bitcoin" to "btc-bitcoin"),
        "bitcoin" to ("bitcoin" to "btc-bitcoin"),
        "eth" to ("ethereum" to "eth-ethereum"),
        "ethereum" to ("ethereum" to "eth-ethereum"),
        "sol" to ("solana" to "sol-solana"),
        "solana" to ("solana" to "sol-solana"),
        "doge" to ("dogecoin" to "doge-dogecoin"),
        "dogecoin" to ("dogecoin" to "doge-dogecoin"),
        "xrp" to ("ripple" to "xrp-xrp"),
        "bnb" to ("binancecoin" to "bnb-binance-coin"),
        "ada" to ("cardano" to "ada-cardano"),
        "ton" to ("the-open-network" to "ton-toncoin"),
        "matic" to ("matic-network" to "matic-polygon"),
        "pol" to ("polygon-ecosystem-token" to "matic-polygon"),
        "usdt" to ("tether" to "usdt-tether"),
        "sui" to ("sui" to "sui-sui")
    )

    fun cryptoPrice(
        coinQuery: String,
        fetcher: HttpFetcher = defaultFetcher
    ): LiveLookupResult {
        val raw = coinQuery.trim().lowercase(Locale.ROOT).ifBlank { "bitcoin" }
        val alias = CRYPTO_ALIASES[raw]
        val cgId = alias?.first ?: raw.replace(" ", "-")
        val cpId = alias?.second ?: raw

        return cachedGet("crypto:$cgId", 60_000L, fetcher) { http ->
            val cgUrl = "https://api.coingecko.com/api/v3/simple/price?ids=${enc(cgId)}&vs_currencies=usd,inr&include_24hr_change=true"
            val cgObj = http.fetch(cgUrl, null, emptyMap())?.let(::parseObj)?.obj(cgId)
            val usd = cgObj?.dbl("usd")
            val inr = cgObj?.dbl("inr")
            val chg = cgObj?.dbl("usd_24h_change")
            if (usd != null) {
                val chgTxt = chg?.let { " (24h ${if (it >= 0) "+" else ""}${formatNum(it)}%)" }.orEmpty()
                val inrTxt = inr?.let { " / ₹${formatMoney(it)}" }.orEmpty()
                return@cachedGet LiveLookupResult(
                    ok = true,
                    category = "crypto",
                    title = "Live Crypto · ${cgId.replaceFirstChar { it.uppercase() }}",
                    summary = "${cgId.uppercase(Locale.ROOT)}: $${formatMoney(usd)}$inrTxt$chgTxt",
                    sourceName = "CoinGecko",
                    sourceUrl = "https://www.coingecko.com/"
                )
            }

            // Fallback: CoinPaprika
            val cpUrl = "https://api.coinpaprika.com/v1/tickers/${enc(cpId)}"
            val cpObj = http.fetch(cpUrl, null, emptyMap())?.let(::parseObj)
            val quoteUsd = cpObj?.obj("quotes")?.obj("USD")
            val cpPrice = quoteUsd?.dbl("price")
            val cpChg = quoteUsd?.dbl("percent_change_24h")
            if (cpPrice != null) {
                val sym = cpObj.str("symbol").orEmpty().ifBlank { cpId.uppercase(Locale.ROOT) }
                val nm = cpObj.str("name").orEmpty().ifBlank { sym }
                val chgTxt = cpChg?.let { " (24h ${if (it >= 0) "+" else ""}${formatNum(it)}%)" }.orEmpty()
                return@cachedGet LiveLookupResult(
                    ok = true,
                    category = "crypto",
                    title = "Live Crypto · $nm ($sym)",
                    summary = "$nm ($sym): $${formatMoney(cpPrice)} USD$chgTxt",
                    sourceName = "CoinPaprika",
                    sourceUrl = "https://coinpaprika.com/"
                )
            }

            LiveLookupResult(
                ok = false,
                category = "crypto",
                title = "Crypto price unavailable",
                summary = "Could not fetch live price for '$coinQuery'. Try coin name or ticker like bitcoin, ethereum, solana.",
                sourceName = "CoinGecko / CoinPaprika",
                sourceUrl = "https://www.coingecko.com/"
            )
        }
    }

    // -------------------------------------------------------------------------
    // 4. India Essential Utilities (Razorpay IFSC, MFAPI.in, PostalPinCode)
    // -------------------------------------------------------------------------

    fun lookupIfsc(rawIfsc: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val code = rawIfsc.trim().uppercase(Locale.ROOT)
        if (!Regex("""^[A-Z]{4}0[A-Z0-9]{6}$""").matches(code)) {
            return LiveLookupResult(
                ok = false,
                category = "ifsc",
                title = "Invalid IFSC format",
                summary = "'$rawIfsc' is not a valid 11-character Indian IFSC code (e.g. HDFC0000240, SBIN0000691).",
                sourceName = "Razorpay IFSC",
                sourceUrl = "https://ifsc.razorpay.com/"
            )
        }
        return cachedGet("ifsc:$code", 30 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://ifsc.razorpay.com/$code", null, emptyMap())
            val obj = raw?.let(::parseObj)
            val bank = obj?.str("BANK")
            if (obj == null || bank.isNullOrBlank()) {
                return@cachedGet LiveLookupResult(
                    ok = false,
                    category = "ifsc",
                    title = "IFSC not found",
                    summary = "No Indian bank branch matched IFSC '$code'.",
                    sourceName = "Razorpay IFSC",
                    sourceUrl = "https://ifsc.razorpay.com/"
                )
            }
            val branch = obj.str("BRANCH").orEmpty()
            val city = obj.str("CITY").orEmpty()
            val state = obj.str("STATE").orEmpty()
            val addr = obj.str("ADDRESS").orEmpty()
            val micr = obj.str("MICR").orEmpty()
            val rails = listOfNotNull(
                "UPI".takeIf { obj.bool("UPI") == true },
                "IMPS".takeIf { obj.bool("IMPS") == true },
                "NEFT".takeIf { obj.bool("NEFT") == true },
                "RTGS".takeIf { obj.bool("RTGS") == true }
            ).joinToString("/")
            val msg = buildString {
                append("$code — $bank ($branch), $city, $state")
                if (addr.isNotBlank()) append("\nAddress: $addr")
                if (micr.isNotBlank()) append(" | MICR: $micr")
                if (rails.isNotBlank()) append(" | Supported: $rails")
            }
            LiveLookupResult(true, "ifsc", "IFSC · $code", msg, "Razorpay IFSC", "https://ifsc.razorpay.com/$code")
        }
    }

    fun lookupMutualFund(queryOrCode: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val clean = queryOrCode.trim()
        if (clean.isBlank()) {
            return LiveLookupResult(false, "mutual_fund", "Missing fund query", "Provide an Indian mutual fund name or AMFI scheme code.", "MFAPI.in", "https://www.mfapi.in/")
        }
        return cachedGet("mf:${clean.lowercase(Locale.ROOT)}", 15 * 60_000L, fetcher) { http ->
            val schemeCode = if (clean.all { it.isDigit() } && clean.length in 5..7) {
                clean
            } else {
                val searchRaw = http.fetch("https://api.mfapi.in/mf/search?q=${enc(clean)}", null, emptyMap())
                val arr = searchRaw?.let(::parseArr)
                val first = arr?.firstOrNull() as? JsonObject
                first?.str("schemeCode")
                    ?: first?.intVal("schemeCode")?.toString()
                    ?: return@cachedGet LiveLookupResult(
                        ok = false,
                        category = "mutual_fund",
                        title = "Mutual fund not found",
                        summary = "No Indian mutual fund scheme matched '$clean'.",
                        sourceName = "MFAPI.in",
                        sourceUrl = "https://www.mfapi.in/"
                    )
            }
            val navRaw = http.fetch("https://api.mfapi.in/mf/$schemeCode/latest", null, emptyMap())
            val obj = navRaw?.let(::parseObj)
            val meta = obj?.obj("meta")
            val latest = obj?.arr("data")?.firstOrNull() as? JsonObject
            val schemeName = meta?.str("scheme_name")
            val nav = latest?.str("nav")
            val navDate = latest?.str("date")
            if (schemeName.isNullOrBlank() || nav.isNullOrBlank()) {
                return@cachedGet LiveLookupResult(false, "mutual_fund", "NAV unavailable", "Could not read latest NAV for scheme $schemeCode.", "MFAPI.in", "https://api.mfapi.in/mf/$schemeCode/latest")
            }
            val house = meta.str("fund_house").orEmpty()
            val cat = meta.str("scheme_category").orEmpty()
            val msg = buildString {
                append("$schemeName (Code $schemeCode): NAV ₹$nav on ${navDate ?: "latest"}")
                if (house.isNotBlank() || cat.isNotBlank()) {
                    append("\n${listOf(house, cat).filter { it.isNotBlank() }.joinToString(" · ")}")
                }
            }
            LiveLookupResult(true, "mutual_fund", "Mutual Fund NAV · $schemeCode", msg, "MFAPI.in", "https://www.mfapi.in/")
        }
    }

    fun lookupPincode(rawPin: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val pin = Regex("""\b(\d{6})\b""").find(rawPin)?.groupValues?.getOrNull(1).orEmpty()
        if (pin.length != 6) {
            return LiveLookupResult(false, "pincode", "Invalid PIN code", "Provide a valid 6-digit Indian PIN code (e.g. 110001).", "PostalPinCode", "https://api.postalpincode.in/")
        }
        return cachedGet("pin:$pin", 30 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://api.postalpincode.in/pincode/$pin", null, emptyMap())
            val rootArr = raw?.let(::parseArr)
            val entry = rootArr?.firstOrNull() as? JsonObject
            val offices = entry?.arr("PostOffice")
            if (entry?.str("Status")?.equals("Success", ignoreCase = true) != true || offices.isNullOrEmpty()) {
                return@cachedGet LiveLookupResult(false, "pincode", "PIN code not found", "No India Post records found for PIN $pin.", "PostalPinCode", "https://api.postalpincode.in/pincode/$pin")
            }
            val lines = offices.take(5).mapNotNull { el ->
                val po = el as? JsonObject ?: return@mapNotNull null
                val name = po.str("Name") ?: return@mapNotNull null
                val dist = po.str("District").orEmpty()
                val state = po.str("State").orEmpty()
                val deliv = po.str("DeliveryStatus").orEmpty()
                "• $name ($dist, $state${if (deliv.isNotBlank()) " — $deliv" else ""})"
            }
            LiveLookupResult(
                ok = lines.isNotEmpty(),
                category = "pincode",
                title = "India PIN $pin",
                summary = "Post offices for $pin:\n${lines.joinToString("\n")}",
                sourceName = "PostalPinCode India",
                sourceUrl = "https://api.postalpincode.in/pincode/$pin"
            )
        }
    }

    private fun dispatchIndiaSmart(query: String, fetcher: HttpFetcher): LiveLookupResult {
        Regex("""\b([A-Za-z]{4}0[A-Za-z0-9]{6})\b""").find(query)?.let {
            return lookupIfsc(it.groupValues[1], fetcher)
        }
        Regex("""\b(\d{6})\b""").find(query)?.let {
            return lookupPincode(it.groupValues[1], fetcher)
        }
        return lookupMutualFund(query, fetcher)
    }

    // -------------------------------------------------------------------------
    // 5. Dictionary, Wikipedia & arXiv
    // -------------------------------------------------------------------------

    fun defineWord(rawWord: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val word = rawWord.trim().lowercase(Locale.ROOT)
        if (word.isBlank()) {
            return LiveLookupResult(false, "dictionary", "Empty word", "Provide an English word to define.", "Free Dictionary", "https://dictionaryapi.dev/")
        }
        return cachedGet("dict:$word", 30 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://api.dictionaryapi.dev/api/v2/entries/en/${enc(word)}", null, emptyMap())
            val arr = raw?.let(::parseArr)
            val first = arr?.firstOrNull() as? JsonObject
            if (first != null) {
                val phonetic = first.str("phonetic").orEmpty().ifBlank {
                    first.arr("phonetics")?.mapNotNull { (it as? JsonObject)?.str("text")?.takeIf(String::isNotBlank) }?.firstOrNull().orEmpty()
                }
                val audio = first.arr("phonetics")?.mapNotNull { (it as? JsonObject)?.str("audio")?.takeIf(String::isNotBlank) }?.firstOrNull().orEmpty()
                val defs = mutableListOf<String>()
                val syns = linkedSetOf<String>()
                for (mEl in first.arr("meanings").orEmpty()) {
                    val m = mEl as? JsonObject ?: continue
                    val pos = m.str("partOfSpeech").orEmpty()
                    m.arr("synonyms")?.forEach { s -> s.strVal()?.takeIf(String::isNotBlank)?.let(syns::add) }
                    for (dEl in m.arr("definitions").orEmpty()) {
                        val d = dEl as? JsonObject ?: continue
                        val defTxt = d.str("definition")?.trim().orEmpty()
                        if (defTxt.isNotBlank() && defs.size < 3) {
                            val ex = d.str("example")?.trim().orEmpty()
                            defs += "[$pos] $defTxt" + (if (ex.isNotBlank()) " (e.g. \"$ex\")" else "")
                        }
                    }
                }
                if (defs.isNotEmpty()) {
                    val sb = StringBuilder()
                    sb.append(word)
                    if (phonetic.isNotBlank()) sb.append(" $phonetic")
                    sb.append(":\n").append(defs.joinToString("\n"))
                    if (syns.isNotEmpty()) sb.append("\nSynonyms: ${syns.take(6).joinToString(", ")}")
                    if (audio.isNotBlank()) sb.append("\nPronunciation audio: $audio")
                    return@cachedGet LiveLookupResult(true, "dictionary", "Dictionary · $word", sb.toString(), "Free Dictionary", "https://dictionaryapi.dev/")
                }
            }

            // Fallback: Datamuse synonyms/related
            val dmRaw = http.fetch("https://api.datamuse.com/words?ml=${enc(word)}&max=8", null, emptyMap())
            val dmArr = dmRaw?.let(::parseArr)
            val related = dmArr?.mapNotNull { (it as? JsonObject)?.str("word") }.orEmpty()
            if (related.isNotEmpty()) {
                return@cachedGet LiveLookupResult(
                    ok = true,
                    category = "dictionary",
                    title = "Related Words · $word",
                    summary = "Related/similar words for '$word': ${related.joinToString(", ")}",
                    sourceName = "Datamuse",
                    sourceUrl = "https://www.datamuse.com/api/"
                )
            }
            LiveLookupResult(false, "dictionary", "Word not found", "Could not find dictionary definition for '$word'.", "Free Dictionary", "https://dictionaryapi.dev/")
        }
    }

    fun wikipediaSummary(topic: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val clean = topic.trim()
        if (clean.isBlank()) {
            return LiveLookupResult(false, "wikipedia", "Empty topic", "Provide a topic to look up on Wikipedia.", "Wikipedia", "https://en.wikipedia.org/")
        }
        return cachedGet("wiki:${clean.lowercase(Locale.ROOT)}", 30 * 60_000L, fetcher) { http ->
            val slug = enc(clean.replace(' ', '_'))
            val raw = http.fetch(
                "https://en.wikipedia.org/api/rest_v1/page/summary/$slug",
                null,
                mapOf("User-Agent" to USER_AGENT)
            )
            val obj = raw?.let(::parseObj)
            val extract = obj?.str("extract")?.trim()
            if (!extract.isNullOrBlank()) {
                val title = obj.str("title").orEmpty().ifBlank { clean }
                val pageUrl = obj.obj("content_urls")?.obj("desktop")?.str("page")
                    ?: "https://en.wikipedia.org/wiki/$slug"
                return@cachedGet LiveLookupResult(true, "wikipedia", "Wikipedia · $title", extract, "Wikipedia", pageUrl)
            }
            LiveLookupResult(false, "wikipedia", "Article not found", "No Wikipedia summary found for '$clean'.", "Wikipedia", "https://en.wikipedia.org/")
        }
    }

    fun searchArxiv(query: String, limit: Int = 5, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val clean = query.trim()
        if (clean.isBlank()) {
            return LiveLookupResult(false, "arxiv", "Empty search query", "Provide a topic or keyword to search arXiv papers.", "arXiv", "https://arxiv.org/")
        }
        val max = limit.coerceIn(1, 8)
        return cachedGet("arxiv:${clean.lowercase(Locale.ROOT)}:$max", 20 * 60_000L, fetcher) { http ->
            val url = "https://export.arxiv.org/api/query?search_query=all:${enc(clean)}&start=0&max_results=$max&sortBy=submittedDate&sortOrder=descending"
            val xml = http.fetch(url, null, mapOf("User-Agent" to USER_AGENT))
                ?: return@cachedGet LiveLookupResult(false, "arxiv", "arXiv unavailable", "Failed to reach arXiv API.", "arXiv", "https://arxiv.org/")
            val entries = Regex("""<entry>([\s\S]*?)</entry>""").findAll(xml).take(max).toList()
            if (entries.isEmpty()) {
                return@cachedGet LiveLookupResult(false, "arxiv", "No papers found", "No arXiv papers matched '$clean'.", "arXiv", "https://arxiv.org/")
            }
            val formatted = entries.mapIndexed { idx, m ->
                val block = m.groupValues[1]
                val title = extractXmlTag(block, "title")?.replace(Regex("\\s+"), " ") ?: "Untitled"
                val idUrl = extractXmlTag(block, "id")?.trim().orEmpty()
                val published = extractXmlTag(block, "published")?.take(10).orEmpty()
                val authors = Regex("""<author>\s*<name>([\s\S]*?)</name>""").findAll(block)
                    .map { it.groupValues[1].trim() }.take(3).joinToString(", ")
                val summary = extractXmlTag(block, "summary")?.replace(Regex("\\s+"), " ")?.take(220).orEmpty()
                "${idx + 1}. $title ($published)\n   Authors: $authors\n   URL: $idUrl\n   Abstract: $summary..."
            }
            LiveLookupResult(true, "arxiv", "arXiv Papers · $clean", formatted.joinToString("\n\n"), "arXiv", "https://arxiv.org/")
        }
    }

    // -------------------------------------------------------------------------
    // 6. Developer, CVE Security & Website Media (Google OSV, npm, Iconify)
    // -------------------------------------------------------------------------

    fun checkPackageVulnerabilities(
        ecosystem: String,
        pkgName: String,
        version: String = "",
        fetcher: HttpFetcher = defaultFetcher
    ): LiveLookupResult {
        val pkg = pkgName.trim()
        if (pkg.isBlank()) {
            return LiveLookupResult(false, "osv", "Missing package name", "Provide package name (and optional ecosystem/version) to scan CVEs via Google OSV.", "OSV", "https://osv.dev/")
        }
        val eco = normalizeOsvEcosystem(ecosystem)
        val ver = version.trim()
        return cachedGet("osv:$eco:$pkg:$ver", 15 * 60_000L, fetcher) { http ->
            val payload = JsonObject(
                buildMap {
                    put("package", JsonObject(mapOf("name" to JsonPrimitive(pkg), "ecosystem" to JsonPrimitive(eco))))
                    if (ver.isNotBlank()) put("version", JsonPrimitive(ver))
                }
            ).toString()
            val raw = http.fetch("https://api.osv.dev/v1/query", payload, emptyMap())
                ?: return@cachedGet LiveLookupResult(false, "osv", "OSV scan failed", "Could not query OSV API for $pkg.", "OSV", "https://osv.dev/")
            val obj = parseObj(raw) ?: return@cachedGet parseFail("osv", "OSV", "https://osv.dev/")
            val vulns = obj.arr("vulns").orEmpty()
            if (vulns.isEmpty()) {
                val target = "$eco:$pkg" + if (ver.isNotBlank()) "@$ver" else ""
                return@cachedGet LiveLookupResult(true, "osv", "OSV Clean · $target", "No known vulnerabilities reported in OSV for $target.", "OSV (Google)", "https://osv.dev/")
            }
            val lines = vulns.take(5).mapNotNull { vEl ->
                val v = vEl as? JsonObject ?: return@mapNotNull null
                val id = v.str("id") ?: return@mapNotNull null
                val summary = v.str("summary")?.ifBlank { null } ?: v.str("details")?.take(140) ?: "Vulnerability advisory"
                "• $id: $summary"
            }
            LiveLookupResult(
                ok = true,
                category = "osv",
                title = "OSV Advisories · $pkg (${vulns.size} found)",
                summary = "Found ${vulns.size} advisories for $eco:$pkg${if (ver.isNotBlank()) "@$ver" else ""}:\n${lines.joinToString("\n")}",
                sourceName = "OSV (Google)",
                sourceUrl = "https://osv.dev/"
            )
        }
    }

    internal fun normalizeOsvEcosystem(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
        "", "js", "node", "nodejs", "npm" -> "npm"
        "py", "pip", "python", "pypi" -> "PyPI"
        "java", "kotlin", "gradle", "android", "maven" -> "Maven"
        "go", "golang" -> "Go"
        "rust", "cargo", "crates", "crates.io" -> "crates.io"
        "nuget", "dotnet", "c#" -> "NuGet"
        "ruby", "gem", "rubygems" -> "RubyGems"
        else -> raw.trim()
    }

    fun npmPackageInfo(pkgName: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val pkg = pkgName.trim()
        if (pkg.isBlank()) {
            return LiveLookupResult(false, "npm", "Missing package name", "Provide an npm package name (e.g. react, vite, tailwindcss).", "npm Registry", "https://www.npmjs.com/")
        }
        return cachedGet("npm:$pkg", 15 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://registry.npmjs.org/${enc(pkg)}/latest", null, emptyMap())
                ?: return@cachedGet LiveLookupResult(false, "npm", "npm package not found", "Could not fetch '$pkg' from npm Registry.", "npm Registry", "https://www.npmjs.com/")
            val obj = parseObj(raw) ?: return@cachedGet parseFail("npm", "npm Registry", "https://www.npmjs.com/")
            val name = obj.str("name").orEmpty().ifBlank { pkg }
            val ver = obj.str("version").orEmpty()
            val desc = obj.str("description").orEmpty()
            val lic = obj.str("license").orEmpty()
            val home = obj.str("homepage").orEmpty().ifBlank { "https://www.npmjs.com/package/$name" }
            LiveLookupResult(
                ok = true,
                category = "npm",
                title = "npm · $name@$ver",
                summary = "$name v$ver${if (lic.isNotBlank()) " ($lic)" else ""}\n$desc\nURL: $home",
                sourceName = "npm Registry",
                sourceUrl = home
            )
        }
    }

    fun searchIcons(query: String, limit: Int = 8, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val clean = query.trim()
        if (clean.isBlank()) {
            return LiveLookupResult(false, "icons", "Missing icon query", "Provide an icon keyword (e.g. home, wallet, shopping-cart, rocket).", "Iconify", "https://iconify.design/")
        }
        val lim = limit.coerceIn(1, 20)
        return cachedGet("icons:${clean.lowercase(Locale.ROOT)}:$lim", 30 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://api.iconify.design/search?query=${enc(clean)}&limit=$lim", null, emptyMap())
                ?: return@cachedGet LiveLookupResult(false, "icons", "Iconify unavailable", "Could not search Iconify icons.", "Iconify", "https://iconify.design/")
            val obj = parseObj(raw) ?: return@cachedGet parseFail("icons", "Iconify", "https://iconify.design/")
            val icons = obj.arr("icons").orEmpty().mapNotNull { it.strVal() }
            if (icons.isEmpty()) {
                return@cachedGet LiveLookupResult(false, "icons", "No icons found", "No Iconify SVG icons matched '$clean'.", "Iconify", "https://iconify.design/")
            }
            val lines = icons.map { id ->
                val svgUrl = if (id.contains(':')) {
                    val (prefix, name) = id.split(':', limit = 2)
                    "https://api.iconify.design/$prefix/$name.svg"
                } else {
                    "https://api.iconify.design/$id.svg"
                }
                "• $id → $svgUrl"
            }
            LiveLookupResult(
                ok = true,
                category = "icons",
                title = "Iconify SVG Icons · $clean",
                summary = lines.joinToString("\n"),
                sourceName = "Iconify",
                sourceUrl = "https://iconify.design/"
            )
        }
    }

    // -------------------------------------------------------------------------
    // 7. Live World Data (USGS Earthquakes, Recipes, Nutrition, Holidays, Space, Jokes, Radio)
    // -------------------------------------------------------------------------

    fun earthquakes(limit: Int = 5, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val lim = limit.coerceIn(1, 10)
        return cachedGet("eq:$lim", 5 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://earthquake.usgs.gov/earthquakes/feed/v1.0/summary/4.5_day.geojson", null, emptyMap())
                ?: return@cachedGet LiveLookupResult(false, "earthquakes", "USGS unavailable", "Failed to fetch live earthquake feed.", "USGS", "https://earthquake.usgs.gov/")
            val obj = parseObj(raw) ?: return@cachedGet parseFail("earthquakes", "USGS", "https://earthquake.usgs.gov/")
            val feats = obj.arr("features").orEmpty().take(lim)
            if (feats.isEmpty()) {
                return@cachedGet LiveLookupResult(true, "earthquakes", "USGS Earthquakes (M4.5+ 24h)", "No M4.5+ earthquakes recorded globally in the last 24 hours.", "USGS", "https://earthquake.usgs.gov/")
            }
            val lines = feats.mapNotNull { el ->
                val props = (el as? JsonObject)?.obj("properties") ?: return@mapNotNull null
                val mag = props.dbl("mag")?.let(::formatNum) ?: "?"
                val place = props.str("place").orEmpty().ifBlank { "Unknown location" }
                "• M$mag — $place"
            }
            LiveLookupResult(true, "earthquakes", "USGS Live Earthquakes (M4.5+ Past 24h)", lines.joinToString("\n"), "USGS", "https://earthquake.usgs.gov/")
        }
    }

    fun searchRecipe(query: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val clean = query.trim().ifBlank { "paneer" }
        return cachedGet("recipe:${clean.lowercase(Locale.ROOT)}", 20 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://www.themealdb.com/api/json/v1/1/search.php?s=${enc(clean)}", null, emptyMap())
                ?: return@cachedGet LiveLookupResult(false, "recipe", "Recipe lookup failed", "Failed to contact TheMealDB.", "TheMealDB", "https://www.themealdb.com/")
            val meals = parseObj(raw)?.arr("meals")
            val meal = meals?.firstOrNull() as? JsonObject
                ?: return@cachedGet LiveLookupResult(false, "recipe", "Recipe not found", "No recipe found matching '$clean'.", "TheMealDB", "https://www.themealdb.com/")
            val name = meal.str("strMeal").orEmpty()
            val area = meal.str("strArea").orEmpty()
            val cat = meal.str("strCategory").orEmpty()
            val ingredients = (1..20).mapNotNull { idx ->
                val ing = meal.str("strIngredient$idx")?.trim().orEmpty()
                val ms = meal.str("strMeasure$idx")?.trim().orEmpty()
                if (ing.isBlank()) null else if (ms.isBlank()) ing else "$ing ($ms)"
            }
            val steps = meal.str("strInstructions")?.trim()?.take(600).orEmpty()
            val url = meal.str("strSource").orEmpty().ifBlank { "https://www.themealdb.com/" }
            val msg = buildString {
                append("$name ($area · $cat)")
                if (ingredients.isNotEmpty()) append("\nIngredients: ${ingredients.joinToString(", ")}")
                if (steps.isNotBlank()) append("\nSteps: $steps")
            }
            LiveLookupResult(true, "recipe", "Recipe · $name", msg, "TheMealDB", url)
        }
    }

    fun foodNutrition(barcodeOrQuery: String, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val clean = barcodeOrQuery.trim()
        val barcode = Regex("""^\d{8,14}$""").find(clean)?.value
        if (barcode == null) {
            return LiveLookupResult(
                ok = false,
                category = "food",
                title = "Barcode required for Open Food Facts",
                summary = "Provide an 8-14 digit product barcode (e.g. 737628064502) for Open Food Facts nutrition lookup, or use category 'recipe' for dish names.",
                sourceName = "Open Food Facts",
                sourceUrl = "https://world.openfoodfacts.org/"
            )
        }
        return cachedGet("food:$barcode", 20 * 60_000L, fetcher) { http ->
            val url = "https://world.openfoodfacts.org/api/v2/product/$barcode.json?fields=product_name,brands,nutriments"
            val raw = http.fetch(url, null, mapOf("User-Agent" to USER_AGENT))
            val obj = raw?.let(::parseObj)
            val product = obj?.obj("product")
            val pName = product?.str("product_name")?.trim().orEmpty()
            if (product == null || pName.isBlank()) {
                return@cachedGet LiveLookupResult(false, "food", "Product not found", "No Open Food Facts product found for barcode '$barcode'.", "Open Food Facts", "https://world.openfoodfacts.org/")
            }
            val brand = product.str("brands").orEmpty()
            val nut = product.obj("nutriments")
            val kcal = nut?.dbl("energy-kcal_100g")
            val prot = nut?.dbl("proteins_100g")
            val carbs = nut?.dbl("carbohydrates_100g")
            val sugar = nut?.dbl("sugars_100g")
            val fat = nut?.dbl("fat_100g")
            val parts = listOfNotNull(
                kcal?.let { "${formatNum(it)} kcal" },
                prot?.let { "Protein ${formatNum(it)}g" },
                carbs?.let { "Carbs ${formatNum(it)}g" },
                sugar?.let { "Sugar ${formatNum(it)}g" },
                fat?.let { "Fat ${formatNum(it)}g" }
            ).joinToString(", ")
            LiveLookupResult(
                ok = true,
                category = "food",
                title = "Nutrition · $pName",
                summary = "$pName${if (brand.isNotBlank()) " ($brand)" else ""}\nPer 100g: ${parts.ifBlank { "Nutrition facts available on Open Food Facts" }}",
                sourceName = "Open Food Facts",
                sourceUrl = "https://world.openfoodfacts.org/product/$barcode"
            )
        }
    }

    fun publicHolidays(countryCode: String, year: Int? = null, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val cc = countryCode.trim().uppercase(Locale.ROOT).take(2).ifBlank { "US" }
        val targetYear = year ?: 2026
        return cachedGet("holidays:$cc:$targetYear", 60 * 60_000L, fetcher) { http ->
            val url = "https://date.nager.at/api/v3/PublicHolidays/$targetYear/$cc"
            val raw = http.fetch(url, null, emptyMap())
            val arr = raw?.let(::parseArr)
            if (arr.isNullOrEmpty()) {
                return@cachedGet LiveLookupResult(
                    ok = false,
                    category = "holidays",
                    title = "Holidays unavailable ($cc $targetYear)",
                    summary = "Nager.Date does not list public holidays for '$cc' in $targetYear.",
                    sourceName = "Nager.Date",
                    sourceUrl = "https://date.nager.at/"
                )
            }
            val lines = arr.take(10).mapNotNull { el ->
                val h = el as? JsonObject ?: return@mapNotNull null
                val d = h.str("date") ?: return@mapNotNull null
                val name = h.str("name") ?: h.str("localName") ?: return@mapNotNull null
                "• $d: $name"
            }
            LiveLookupResult(true, "holidays", "Public Holidays · $cc ($targetYear)", lines.joinToString("\n"), "Nager.Date", "https://date.nager.at/")
        }
    }

    fun spaceNews(limit: Int = 4, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val lim = limit.coerceIn(1, 8)
        return cachedGet("spacenews:$lim", 10 * 60_000L, fetcher) { http ->
            val raw = http.fetch("https://api.spaceflightnewsapi.net/v4/articles/?limit=$lim", null, emptyMap())
            val results = raw?.let(::parseObj)?.arr("results").orEmpty()
            if (results.isEmpty()) {
                return@cachedGet LiveLookupResult(false, "space", "Space news unavailable", "Could not fetch Spaceflight News articles.", "Spaceflight News", "https://spaceflightnewsapi.net/")
            }
            val lines = results.mapNotNull { el ->
                val a = el as? JsonObject ?: return@mapNotNull null
                val title = a.str("title") ?: return@mapNotNull null
                val site = a.str("news_site").orEmpty()
                val pub = a.str("published_at")?.take(10).orEmpty()
                val url = a.str("url").orEmpty()
                "• $title ($site, $pub)\n  $url"
            }
            LiveLookupResult(true, "space", "Latest Spaceflight News", lines.joinToString("\n"), "Spaceflight News API", "https://spaceflightnewsapi.net/")
        }
    }

    fun programmingJoke(category: String = "Programming", fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val cleanCat = when (category.trim().lowercase(Locale.ROOT)) {
            "misc", "general" -> "Misc"
            "pun" -> "Pun"
            "any" -> "Any"
            else -> "Programming"
        }
        val url = "https://v2.jokeapi.dev/joke/$cleanCat?blacklistFlags=nsfw,religious,political,racist,sexist,explicit"
        val raw = fetcher.fetch(url, null, emptyMap())
        val obj = raw?.let(::parseObj)
            ?: return LiveLookupResult(false, "joke", "Joke unavailable", "Could not fetch a joke right now.", "JokeAPI", "https://v2.jokeapi.dev/")
        if (obj.bool("error") == true) {
            return LiveLookupResult(false, "joke", "Joke unavailable", obj.str("message") ?: "JokeAPI returned error.", "JokeAPI", "https://v2.jokeapi.dev/")
        }
        val text = if (obj.str("type") == "twopart") {
            "${obj.str("setup").orEmpty()}\n${obj.str("delivery").orEmpty()}".trim()
        } else {
            obj.str("joke").orEmpty().trim()
        }
        if (text.isBlank()) {
            return LiveLookupResult(false, "joke", "Joke empty", "No joke returned.", "JokeAPI", "https://v2.jokeapi.dev/")
        }
        return LiveLookupResult(true, "joke", "Safe Joke ($cleanCat)", text, "JokeAPI", "https://v2.jokeapi.dev/")
    }

    fun radioStations(countryOrTag: String = "IN", limit: Int = 5, fetcher: HttpFetcher = defaultFetcher): LiveLookupResult {
        val q = countryOrTag.trim().ifBlank { "IN" }
        val lim = limit.coerceIn(1, 10)
        return cachedGet("radio:${q.lowercase(Locale.ROOT)}:$lim", 10 * 60_000L, fetcher) { http ->
            val url = if (q.length == 2 && q.all { it.isLetter() }) {
                "https://de1.api.radio-browser.info/json/stations/bycountrycodeexact/${q.uppercase(Locale.ROOT)}?limit=$lim&hidebroken=true&order=votes&reverse=true"
            } else {
                "https://de1.api.radio-browser.info/json/stations/search?name=${enc(q)}&limit=$lim&hidebroken=true&order=votes&reverse=true"
            }
            val arr = http.fetch(url, null, mapOf("User-Agent" to USER_AGENT))?.let(::parseArr)
            if (arr.isNullOrEmpty()) {
                return@cachedGet LiveLookupResult(false, "radio", "No stations found", "No live internet radio stations matched '$q'.", "Radio Browser", "https://www.radio-browser.info/")
            }
            val lines = arr.take(lim).mapNotNull { el ->
                val st = el as? JsonObject ?: return@mapNotNull null
                val name = st.str("name")?.trim() ?: return@mapNotNull null
                val stream = st.str("url_resolved")?.ifBlank { null } ?: st.str("url").orEmpty()
                val tags = st.str("tags").orEmpty().take(50)
                "• $name${if (tags.isNotBlank()) " [$tags]" else ""} → $stream"
            }
            LiveLookupResult(true, "radio", "Live Internet Radio · $q", lines.joinToString("\n"), "Radio Browser", "https://www.radio-browser.info/")
        }
    }

    // -------------------------------------------------------------------------
    // Helpers (Safe kotlinx.serialization JSON + XML + Formatting)
    // -------------------------------------------------------------------------

    private fun parseObj(raw: String): JsonObject? =
        runCatching { jsonParser.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    private fun parseArr(raw: String): JsonArray? =
        runCatching { jsonParser.parseToJsonElement(raw) as? JsonArray }.getOrNull()

    private fun parseFail(cat: String, source: String, url: String) =
        LiveLookupResult(false, cat, "Parse error", "Received malformed JSON from $source.", source, url)

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.str(key: String): String? = this[key]?.strVal()
    private fun JsonObject.dbl(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
    private fun JsonObject.intVal(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

    private fun JsonElement.strVal(): String? {
        if (this is JsonNull) return null
        val p = this as? JsonPrimitive ?: return null
        return p.content
    }

    private fun JsonElement.dblVal(): Double? = (this as? JsonPrimitive)?.doubleOrNull
    private fun JsonElement.intVal(): Int? = (this as? JsonPrimitive)?.intOrNull ?: (this as? JsonPrimitive)?.doubleOrNull?.roundToInt()

    private fun extractXmlTag(xml: String, tag: String): String? {
        val m = Regex("""<$tag(?:\s+[^>]*)?>([\s\S]*?)</$tag>""").find(xml) ?: return null
        return m.groupValues[1]
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim()
    }

    private fun formatNum(value: Double?): String {
        if (value == null || !value.isFinite()) return "?"
        return if (value % 1.0 == 0.0) value.toLong().toString()
        else String.format(Locale.US, "%.1f", value)
    }

    private fun formatMoney(value: Double): String {
        if (!value.isFinite()) return "?"
        return if (value >= 1000.0) String.format(Locale.US, "%,.2f", value)
        else if (value >= 1.0) String.format(Locale.US, "%.2f", value)
        else String.format(Locale.US, "%.4f", value)
    }

    private fun formatRate(value: Double): String {
        if (!value.isFinite()) return "?"
        return if (value >= 1.0) String.format(Locale.US, "%.4f", value)
        else String.format(Locale.US, "%.6f", value)
    }
}
