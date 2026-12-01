package com.example.gemini.data.web

import org.json.JSONArray
import org.json.JSONObject

/**
 * live_data_mcp: Built-in Zero-Key Real-Time & Public Data MCP server served by
 * [com.example.gemini.data.remote.AndroidLocalBridgeServer] at `/live_data`.
 * Backed by verified `Auth: No` HTTPS APIs from `public-apis/public-apis` via [LiveDataApiClient].
 */
object LiveDataMcp {

    const val INSTRUCTIONS = "Provides live, keyless real-time & verified reference data from public APIs: " +
        "live_weather (forecast & US AQI/PM2.5), live_currency_convert (150+ currencies), live_crypto_price (USD/INR live price), " +
        "live_dictionary (definitions, phonetics, synonyms), live_wikipedia (encyclopedia summary), live_arxiv_search (research papers), " +
        "live_india_lookup (Razorpay IFSC, India Mutual Fund NAV via MFAPI, India Post PIN code), " +
        "live_osv_vuln_check (Google OSV CVE vulnerability audit for npm/PyPI/Maven/Go/crates.io), live_npm_package (latest npm metadata), " +
        "live_iconify_search (SVG icon URLs across 200+ icon sets for web/UI builders), live_earthquakes (USGS live feed), " +
        "live_recipe (TheMealDB recipes), live_food_nutrition (Open Food Facts barcode nutrition), live_holidays (Nager.Date public holidays), " +
        "live_space_news (Spaceflight News), live_joke (safe programming joke), and live_radio (live internet radio stations)."

    private fun prop(type: String, description: String, enum: List<String>? = null) = JSONObject().apply {
        put("type", type)
        put("description", description)
        enum?.let { put("enum", JSONArray(it)) }
    }

    private fun tool(
        name: String,
        description: String,
        required: List<String> = emptyList(),
        vararg props: Pair<String, JSONObject>
    ) = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("inputSchema", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
            if (required.isNotEmpty()) put("required", JSONArray(required))
        })
    }

    fun tools(): JSONArray = JSONArray().apply {
        put(tool("live_weather", "Live weather forecast & air quality (US AQI / PM2.5) for any city or lat,lon via Open-Meteo + Nominatim.",
            listOf("location"),
            "location" to prop("string", "City name or 'lat,lon' (e.g. 'Lucknow', 'New Delhi', '28.61,77.20')"),
            "days" to prop("integer", "Forecast days (1-7, default 3)")))
        put(tool("live_currency_convert", "Convert currencies accurately using ECB/Frankfurter + 150+ Currency-api CDN rates.",
            listOf("from", "to"),
            "amount" to prop("number", "Amount to convert (default 1.0)"),
            "from" to prop("string", "Source currency code (e.g. 'USD', 'AED', 'EUR')"),
            "to" to prop("string", "Target currency code (e.g. 'INR', 'USD')")))
        put(tool("live_crypto_price", "Live cryptocurrency price in USD & INR with 24h change via CoinGecko + CoinPaprika.",
            listOf("coin"),
            "coin" to prop("string", "Coin ticker or id (e.g. 'btc', 'bitcoin', 'eth', 'sol', 'doge')")))
        put(tool("live_dictionary", "English word definitions, phonetics, pronunciation audio URL, examples, and synonyms.",
            listOf("word"),
            "word" to prop("string", "English word to define")))
        put(tool("live_wikipedia", "Verified Wikipedia summary and canonical page URL for a topic.",
            listOf("topic"),
            "topic" to prop("string", "Wikipedia topic or title")))
        put(tool("live_arxiv_search", "Search latest arXiv academic papers (AI, CS, physics, math) with authors and abstracts.",
            listOf("query"),
            "query" to prop("string", "Research query"),
            "limit" to prop("integer", "Max papers (1-8, default 5)")))
        put(tool("live_india_lookup", "India utilities: Razorpay IFSC lookup, India Mutual Fund latest NAV (MFAPI.in), or 6-digit India PIN code details.",
            listOf("query"),
            "query" to prop("string", "IFSC code (e.g. HDFC0000240), mutual fund name/code (e.g. Parag Parikh Flexi Cap), or 6-digit PIN code"),
            "kind" to prop("string", "Optional explicit type", listOf("auto", "ifsc", "mutual_fund", "pincode"))))
        put(tool("live_osv_vuln_check", "Audit a package and optional version for known CVEs using Google's OSV database.",
            listOf("package_name"),
            "package_name" to prop("string", "Package name (e.g. 'lodash', 'react', 'requests')"),
            "ecosystem" to prop("string", "Ecosystem: npm, PyPI, Maven, Go, crates.io (default npm)"),
            "version" to prop("string", "Optional version string to filter exact advisories")))
        put(tool("live_npm_package", "Fetch latest npm package version, license, description, and homepage from npm Registry.",
            listOf("package_name"),
            "package_name" to prop("string", "Exact npm package name")))
        put(tool("live_iconify_search", "Search 200+ open-source SVG icon sets via Iconify and return ready-to-embed SVG URLs for websites/UI.",
            listOf("query"),
            "query" to prop("string", "Icon keyword (e.g. 'shopping-cart', 'rocket', 'sun', 'shield')"),
            "limit" to prop("integer", "Max icons (1-20, default 8)")))
        put(tool("live_earthquakes", "Live global M4.5+ earthquakes in the past 24 hours from USGS.",
            emptyList(),
            "limit" to prop("integer", "Max events (1-10, default 5)")))
        put(tool("live_recipe", "Search cooking recipes with full ingredients and preparation steps from TheMealDB.",
            listOf("query"),
            "query" to prop("string", "Dish or ingredient name (e.g. 'paneer', 'biryani', 'pasta')")))
        put(tool("live_food_nutrition", "Look up food nutrition facts per 100g by 8-14 digit barcode via Open Food Facts.",
            listOf("barcode"),
            "barcode" to prop("string", "Product EAN/UPC barcode digits")))
        put(tool("live_holidays", "Public holidays for a given country code and year via Nager.Date.",
            listOf("country_code"),
            "country_code" to prop("string", "2-letter ISO country code (e.g. 'US', 'GB', 'DE', 'JP')"),
            "year" to prop("integer", "Year (default 2026)")))
        put(tool("live_space_news", "Latest spaceflight and aerospace news articles.",
            emptyList(),
            "limit" to prop("integer", "Max articles (1-8, default 4)")))
        put(tool("live_joke", "Safe programming or general joke without NSFW/explicit content.",
            emptyList(),
            "category" to prop("string", "Programming, Misc, Pun, or Any (default Programming)")))
        put(tool("live_radio", "Find live streaming internet radio stations by 2-letter country code (e.g. 'IN') or name.",
            emptyList(),
            "query" to prop("string", "Country code (IN, US, UK) or station keyword"),
            "limit" to prop("integer", "Max stations (1-10, default 5)")))
    }

    private fun toMcpResult(res: LiveDataApiClient.LiveLookupResult): JSONObject {
        val text = buildString {
            append(res.title)
            append("\n")
            append(res.summary)
            if (res.sourceUrl.isNotBlank()) {
                append("\nSource: ").append(res.sourceName).append(" (").append(res.sourceUrl).append(")")
            }
        }
        return JSONObject().apply {
            put("content", JSONArray().put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            }))
            if (!res.ok) put("isError", true)
        }
    }

    suspend fun call(name: String, args: JSONObject): JSONObject {
        val res = when (name) {
            "live_weather" -> LiveDataApiClient.weatherAndAqi(
                args.optString("location", "New Delhi"),
                days = args.optInt("days", 3)
            )
            "live_currency_convert" -> LiveDataApiClient.convertCurrency(
                amount = args.optDouble("amount", 1.0),
                fromCurrency = args.optString("from", "USD"),
                toCurrency = args.optString("to", "INR")
            )
            "live_crypto_price" -> LiveDataApiClient.cryptoPrice(args.optString("coin", "bitcoin"))
            "live_dictionary" -> LiveDataApiClient.defineWord(args.optString("word", ""))
            "live_wikipedia" -> LiveDataApiClient.wikipediaSummary(args.optString("topic", ""))
            "live_arxiv_search" -> LiveDataApiClient.searchArxiv(
                args.optString("query", ""),
                limit = args.optInt("limit", 5)
            )
            "live_india_lookup" -> {
                val kind = args.optString("kind", "auto").trim().lowercase()
                val q = args.optString("query", "")
                when (kind) {
                    "ifsc" -> LiveDataApiClient.lookupIfsc(q)
                    "mutual_fund" -> LiveDataApiClient.lookupMutualFund(q)
                    "pincode" -> LiveDataApiClient.lookupPincode(q)
                    else -> LiveDataApiClient.dispatch("india", q)
                }
            }
            "live_osv_vuln_check" -> LiveDataApiClient.checkPackageVulnerabilities(
                ecosystem = args.optString("ecosystem", "npm"),
                pkgName = args.optString("package_name", ""),
                version = args.optString("version", "")
            )
            "live_npm_package" -> LiveDataApiClient.npmPackageInfo(args.optString("package_name", ""))
            "live_iconify_search" -> LiveDataApiClient.searchIcons(
                args.optString("query", ""),
                limit = args.optInt("limit", 8)
            )
            "live_earthquakes" -> LiveDataApiClient.earthquakes(limit = args.optInt("limit", 5))
            "live_recipe" -> LiveDataApiClient.searchRecipe(args.optString("query", ""))
            "live_food_nutrition" -> LiveDataApiClient.foodNutrition(args.optString("barcode", ""))
            "live_holidays" -> LiveDataApiClient.publicHolidays(
                countryCode = args.optString("country_code", "US"),
                year = if (args.has("year")) args.optInt("year") else null
            )
            "live_space_news" -> LiveDataApiClient.spaceNews(limit = args.optInt("limit", 4))
            "live_joke" -> LiveDataApiClient.programmingJoke(args.optString("category", "Programming"))
            "live_radio" -> LiveDataApiClient.radioStations(
                countryOrTag = args.optString("query", "IN"),
                limit = args.optInt("limit", 5)
            )
            else -> LiveDataApiClient.LiveLookupResult(
                ok = false,
                category = "mcp",
                title = "Unknown tool",
                summary = "Unknown live_data tool '$name'.",
                sourceName = "live_data_mcp",
                sourceUrl = ""
            )
        }
        return toMcpResult(res)
    }
}
