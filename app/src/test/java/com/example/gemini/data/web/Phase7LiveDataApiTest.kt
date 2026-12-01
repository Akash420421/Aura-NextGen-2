package com.example.gemini.data.web

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Deterministic JVM unit tests for Phase 7 Zero-Key Public API integrations ([LiveDataApiClient]):
 * covers Nominatim+Open-Meteo weather/AQI, Frankfurter + Currency-api fallback, CoinGecko + CoinPaprika,
 * Razorpay IFSC validation/parsing, MFAPI India search+NAV, India PIN code, Free Dictionary + Datamuse,
 * Wikipedia summary, arXiv Atom XML parser, Google OSV CVE check, npm registry, Iconify SVG URLs,
 * USGS Earthquakes, TheMealDB recipes, OpenFoodFacts barcode guard, Nager.Date holidays, Spaceflight News,
 * JokeAPI, Radio Browser, and unified suspend dispatch.
 */
class Phase7LiveDataApiTest {

    @Before
    fun resetCache() {
        LiveDataApiClient.clearCache()
    }

    @Test
    fun `weatherAndAqi geocodes city and formats weather plus PM25 AQI`() {
        val mockHttp = LiveDataApiClient.HttpFetcher { url, _, _ ->
            when {
                url.contains("nominatim.openstreetmap.org") ->
                    """[{"lat":"26.8467","lon":"80.9462","display_name":"Lucknow, Uttar Pradesh, India"}]"""
                url.contains("api.open-meteo.com/v1/forecast") -> """
                    {
                      "current": {
                        "time": "2026-12-02T01:00",
                        "temperature_2m": 18.5,
                        "apparent_temperature": 17.8,
                        "relative_humidity_2m": 64,
                        "precipitation": 0.0,
                        "weather_code": 2,
                        "wind_speed_10m": 7.4
                      },
                      "daily": {
                        "time": ["2026-12-02", "2026-12-03"],
                        "temperature_2m_max": [25.0, 26.2],
                        "temperature_2m_min": [12.0, 13.0],
                        "precipitation_probability_max": [10, 5],
                        "weather_code": [2, 0]
                      }
                    }
                """.trimIndent()
                url.contains("air-quality-api.open-meteo.com") ->
                    """{"current":{"us_aqi":118,"pm2_5":42.3}}"""
                else -> null
            }
        }

        val res = LiveDataApiClient.weatherAndAqi("Lucknow", days = 2, fetcher = mockHttp)
        assertTrue(res.ok)
        assertTrue(res.summary.contains("Lucknow"))
        assertTrue(res.summary.contains("18.5°C"))
        assertTrue(res.summary.contains("Partly cloudy"))
        assertTrue(res.summary.contains("US AQI 118"))
        assertTrue(res.summary.contains("PM2.5 42.3"))
        assertTrue(res.summary.contains("2026-12-03: Clear sky"))
    }

    @Test
    fun `convertCurrency uses Frankfurter first and falls back to Currency-api CDN`() {
        val primaryHttp = LiveDataApiClient.HttpFetcher { url, _, _ ->
            if (url.contains("api.frankfurter.dev")) """{"date":"2026-12-01","rates":{"INR":92.5}}""" else null
        }
        val usdToInr = LiveDataApiClient.convertCurrency(10.0, "usd", "inr", fetcher = primaryHttp)
        assertTrue(usdToInr.ok)
        assertEquals("Frankfurter", usdToInr.sourceName)
        assertTrue(usdToInr.summary.contains("925.00 INR"))

        val fallbackHttp = LiveDataApiClient.HttpFetcher { url, _, _ ->
            when {
                url.contains("api.frankfurter.dev") -> null
                url.contains("@fawazahmed0/currency-api") -> """{"date":"2026-12-01","aed":{"inr":25.18}}"""
                else -> null
            }
        }
        val aedToInr = LiveDataApiClient.convertCurrencyFromQuery("100 AED to INR", fetcher = fallbackHttp)
        assertTrue(aedToInr.ok)
        assertEquals("Currency-api", aedToInr.sourceName)
        assertTrue(aedToInr.summary.contains("2,518.00 INR"))
    }

    @Test
    fun `cryptoPrice resolves ticker aliases via CoinGecko and falls back to CoinPaprika`() {
        val cgHttp = LiveDataApiClient.HttpFetcher { url, _, _ ->
            if (url.contains("coingecko.com")) """{"bitcoin":{"usd":60732,"inr":5617916,"usd_24h_change":2.4}}""" else null
        }
        val btc = LiveDataApiClient.cryptoPrice("btc", fetcher = cgHttp)
        assertTrue(btc.ok)
        assertEquals("CoinGecko", btc.sourceName)
        assertTrue(btc.summary.contains("60,732.00"))
        assertTrue(btc.summary.contains("+2.4%"))

        val cpHttp = LiveDataApiClient.HttpFetcher { url, _, _ ->
            if (url.contains("coinpaprika.com")) {
                """{"name":"Solana","symbol":"SOL","quotes":{"USD":{"price":145.5,"percent_change_24h":-1.2}}}"""
            } else null
        }
        val sol = LiveDataApiClient.cryptoPrice("sol", fetcher = cpHttp)
        assertTrue(sol.ok)
        assertEquals("CoinPaprika", sol.sourceName)
        assertTrue(sol.summary.contains("145.50"))
    }

    @Test
    fun `india utilities parse IFSC, Mutual Fund NAV, and India PIN codes cleanly`() {
        val badIfsc = LiveDataApiClient.lookupIfsc("INVALID", fetcher = { _, _, _ -> null })
        assertFalse(badIfsc.ok)

        val mockHttp = LiveDataApiClient.HttpFetcher { url, _, _ ->
            when {
                url.contains("ifsc.razorpay.com/HDFC0000240") ->
                    """{"BANK":"HDFC Bank","BRANCH":"MUMBAI - SANDOZ HOUSE","CITY":"MUMBAI","STATE":"MAHARASHTRA","MICR":"400240002","UPI":true,"IMPS":true,"NEFT":true,"RTGS":true}"""
                url.contains("api.mfapi.in/mf/search") ->
                    """[{"schemeCode":122639,"schemeName":"Parag Parikh Flexi Cap Fund - Direct Plan - Growth"}]"""
                url.contains("api.mfapi.in/mf/122639/latest") ->
                    """{"meta":{"fund_house":"PPFAS Mutual Fund","scheme_category":"Equity Scheme","scheme_name":"Parag Parikh Flexi Cap Fund - Direct Plan - Growth"},"data":[{"date":"30-11-2026","nav":"88.45"}]}"""
                url.contains("api.postalpincode.in/pincode/110001") ->
                    """[{"Status":"Success","PostOffice":[{"Name":"Baroda House","District":"Central Delhi","State":"Delhi","DeliveryStatus":"Non-Delivery"}]}]"""
                else -> null
            }
        }

        val ifsc = LiveDataApiClient.lookupIfsc("hdfc0000240", fetcher = mockHttp)
        assertTrue(ifsc.ok)
        assertTrue(ifsc.summary.contains("HDFC Bank"))
        assertTrue(ifsc.summary.contains("UPI/IMPS/NEFT/RTGS"))

        val mf = LiveDataApiClient.lookupMutualFund("Parag Parikh Flexi Cap", fetcher = mockHttp)
        assertTrue(mf.ok)
        assertTrue(mf.summary.contains("88.45"))

        val pin = LiveDataApiClient.lookupPincode("PIN 110001", fetcher = mockHttp)
        assertTrue(pin.ok)
        assertTrue(pin.summary.contains("Baroda House"))
    }

    @Test
    fun `dictionary, wikipedia, and arxiv parsers produce crisp structured answers`() {
        val mockHttp = LiveDataApiClient.HttpFetcher { url, _, _ ->
            when {
                url.contains("dictionaryapi.dev") -> """
                    [{"word":"serendipity","phonetic":"/ˌsɛɹənˈdɪpɪti/","meanings":[{"partOfSpeech":"noun","synonyms":["luck","fortuity"],"definitions":[{"definition":"Finding good things without looking for them.","example":"Finding that book was pure serendipity."}]}]}]
                """.trimIndent()
                url.contains("wikipedia.org") ->
                    """{"title":"India","extract":"India is a country in South Asia.","content_urls":{"desktop":{"page":"https://en.wikipedia.org/wiki/India"}}}"""
                url.contains("export.arxiv.org") -> """
                    <feed><entry><id>https://arxiv.org/abs/2601.00001</id><published>2026-01-15T00:00:00Z</published><title>Fast Voice Agents</title><author><name>A. Researcher</name></author><summary>Low latency duplex voice pipelines.</summary></entry></feed>
                """.trimIndent()
                else -> null
            }
        }

        val dict = LiveDataApiClient.defineWord("serendipity", fetcher = mockHttp)
        assertTrue(dict.ok)
        assertTrue(dict.summary.contains("Finding good things"))
        assertTrue(dict.summary.contains("luck, fortuity"))

        val wiki = LiveDataApiClient.wikipediaSummary("India", fetcher = mockHttp)
        assertTrue(wiki.ok)
        assertEquals("https://en.wikipedia.org/wiki/India", wiki.sourceUrl)

        val arxiv = LiveDataApiClient.searchArxiv("voice agents", fetcher = mockHttp)
        assertTrue(arxiv.ok)
        assertTrue(arxiv.summary.contains("Fast Voice Agents"))
        assertTrue(arxiv.summary.contains("2026-01-15"))
    }

    @Test
    fun `developer security OSV, npm, Iconify, earthquakes, recipes, food, holidays, space, joke and radio work`() {
        assertEquals("PyPI", LiveDataApiClient.normalizeOsvEcosystem("python"))
        assertEquals("Maven", LiveDataApiClient.normalizeOsvEcosystem("android"))
        assertEquals("Go", LiveDataApiClient.normalizeOsvEcosystem("golang"))

        var capturedOsvBody: String? = null
        val mockHttp = LiveDataApiClient.HttpFetcher { url, body, _ ->
            when {
                url.contains("api.osv.dev/v1/query") -> {
                    capturedOsvBody = body
                    """{"vulns":[{"id":"GHSA-29mw-wpgm-hmr9","summary":"ReDoS in lodash"}]}"""
                }
                url.contains("registry.npmjs.org/react/latest") ->
                    """{"name":"react","version":"19.1.0","description":"React library","license":"MIT","homepage":"https://react.dev"}"""
                url.contains("api.iconify.design/search") ->
                    """{"icons":["lucide:home","mdi:wallet"]}"""
                url.contains("earthquake.usgs.gov") ->
                    """{"features":[{"properties":{"mag":5.4,"place":"50 km NW of Tokyo, Japan"}}]}"""
                url.contains("themealdb.com") ->
                    """{"meals":[{"strMeal":"Matar Paneer","strArea":"Indian","strCategory":"Vegetarian","strIngredient1":"Paneer","strMeasure1":"250g","strInstructions":"Cook paneer in tomato gravy."}]}"""
                url.contains("openfoodfacts.org") ->
                    """{"product":{"product_name":"Rolled Oats","brands":"Quaker","nutriments":{"energy-kcal_100g":380,"proteins_100g":13.0}}}"""
                url.contains("date.nager.at") ->
                    """[{"date":"2026-01-01","name":"New Year's Day"}]"""
                url.contains("spaceflightnewsapi.net") ->
                    """{"results":[{"title":"ISRO Launch Success","news_site":"SpaceNews","published_at":"2026-12-01T10:00:00Z","url":"https://spacenews.com/test"}]}"""
                url.contains("v2.jokeapi.dev") ->
                    """{"error":false,"type":"single","joke":"Why do Java devs wear glasses? Because they don't C#."}"""
                url.contains("radio-browser.info") ->
                    """[{"name":"Vividh Bharati","url_resolved":"https://stream.example.com/vb.mp3","tags":"hindi,classic"}]"""
                else -> null
            }
        }

        val osv = LiveDataApiClient.checkPackageVulnerabilities("node", "lodash", "4.17.20", fetcher = mockHttp)
        assertTrue(osv.ok)
        assertTrue(capturedOsvBody.orEmpty().contains("\"ecosystem\":\"npm\""))
        assertTrue(osv.summary.contains("GHSA-29mw-wpgm-hmr9"))

        val npm = LiveDataApiClient.npmPackageInfo("react", fetcher = mockHttp)
        assertTrue(npm.ok)
        assertTrue(npm.summary.contains("react v19.1.0"))

        val icons = LiveDataApiClient.searchIcons("home", fetcher = mockHttp)
        assertTrue(icons.ok)
        assertTrue(icons.summary.contains("https://api.iconify.design/lucide/home.svg"))

        val eq = LiveDataApiClient.earthquakes(fetcher = mockHttp)
        assertTrue(eq.ok)
        assertTrue(eq.summary.contains("M5.4"))

        val recipe = LiveDataApiClient.searchRecipe("paneer", fetcher = mockHttp)
        assertTrue(recipe.ok)
        assertTrue(recipe.summary.contains("Matar Paneer"))

        val badFood = LiveDataApiClient.foodNutrition("paneer", fetcher = mockHttp)
        assertFalse(badFood.ok) // non-barcode cleanly rejects instead of calling blocked search HTML

        val goodFood = LiveDataApiClient.foodNutrition("737628064502", fetcher = mockHttp)
        assertTrue(goodFood.ok)
        assertTrue(goodFood.summary.contains("Rolled Oats"))

        val hol = LiveDataApiClient.publicHolidays("US", 2026, fetcher = mockHttp)
        assertTrue(hol.ok)
        assertTrue(hol.summary.contains("New Year's Day"))

        val space = LiveDataApiClient.spaceNews(fetcher = mockHttp)
        assertTrue(space.ok)
        assertTrue(space.summary.contains("ISRO Launch Success"))

        val joke = LiveDataApiClient.programmingJoke(fetcher = mockHttp)
        assertTrue(joke.ok)
        assertTrue(joke.summary.contains("C#"))

        val radio = LiveDataApiClient.radioStations("IN", fetcher = mockHttp)
        assertTrue(radio.ok)
        assertTrue(radio.summary.contains("Vividh Bharati"))

        val routedIndia = runBlocking { LiveDataApiClient.dispatch("india", "110001", fetcher = { _, _, _ ->
            """[{"Status":"Success","PostOffice":[{"Name":"Connaught Place","District":"New Delhi","State":"Delhi","DeliveryStatus":"Delivery"}]}]"""
        }) }
        assertTrue(routedIndia.ok)
        assertTrue(routedIndia.summary.contains("Connaught Place"))
    }
}
