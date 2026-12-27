package com.example.gemini.data.live

import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationManager
import android.net.Uri
import android.util.Log
import com.example.gemini.data.jarvis.JarvisPreferences
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight Google Maps REST helper for Aura Voice Mode:
 * - Places Text Search (find nearby petrol pumps / shops / addresses)
 * - Directions API (driving/walking/transit steps)
 * - Opens the route in Aura's in-app browser map UI
 * - Tracks turn-by-turn progress and re-routes when the user leaves the route
 */
object GoogleMapsVoiceNavigator {
    private const val TAG = "GoogleMapsVoiceNavigator"

    data class LatLng(val lat: Double, val lng: Double)

    data class RouteStep(
        val instruction: String,
        val distanceText: String,
        val maneuver: String,
        val start: LatLng,
        val end: LatLng
    )

    class ActiveRoute(
        val destinationLabel: String,
        val destinationLat: Double?,
        val destinationLng: Double?,
        val mode: String,
        val steps: List<RouteStep>,
        val distanceText: String,
        val durationText: String,
        val mapUrl: String
    ) {
        @Volatile var currentStepIndex: Int = 0
        @Volatile var lastAnnouncedAtMs: Long = 0L
        @Volatile var offRouteCount: Int = 0
    }

    data class NavUpdate(
        val instruction: String,
        val arrived: Boolean = false,
        val routeChanged: Boolean = false
    )

    @Volatile
    var activeRoute: ActiveRoute? = null
        private set

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    fun isConfigured(context: Context): Boolean {
        runCatching { JarvisPreferences.init(context) }
        return JarvisPreferences.mapsApiKey.value.isNotBlank()
    }

    private fun apiKey(context: Context): String {
        runCatching { JarvisPreferences.init(context) }
        return JarvisPreferences.mapsApiKey.value.trim()
    }

    private fun httpGetJson(url: String): JSONObject {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AuraVoiceMode/1.0")
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${body.take(160)}")
            }
            return JSONObject(body)
        }
    }

    private fun formatLatLng(p: LatLng): String =
        String.format(Locale.US, "%.6f,%.6f", p.lat, p.lng)

    @SuppressLint("MissingPermission")
    fun currentLocation(context: Context): LatLng? = runCatching {
        val app = context.applicationContext
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        )
        val best = providers.mapNotNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        }.maxByOrNull { it.time } ?: return null
        LatLng(best.latitude, best.longitude)
    }.getOrNull()

    private fun stripHtml(raw: String): String {
        if (raw.isBlank()) return ""
        val noTags = raw
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
        return noTags.replace(Regex("\\s+"), " ").trim()
    }

    private fun errorResult(message: String, key: String = "status"): JSONObject =
        JSONObject().put(key, "error").put("message", message)

    private fun missingKeyMessage(): String =
        "Google Maps API key is not configured. Ask the user to open Settings → Aura Voice & Speech → Gemini Live API and enter their Google Maps API key (Places + Directions enabled)."

    fun searchPlaces(context: Context, query: String, limit: Int = 3): JSONObject {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return errorResult("Search query cannot be empty.")
        val key = apiKey(context)
        if (key.isBlank()) return errorResult(missingKeyMessage(), "error")
        val origin = currentLocation(context)
        return try {
            val url = buildString {
                append("https://maps.googleapis.com/maps/api/place/textsearch/json?query=")
                append(Uri.encode(cleanQuery))
                append("&language=en&key=")
                append(Uri.encode(key))
                if (origin != null) {
                    append("&location=").append(formatLatLng(origin))
                    append("&radius=20000")
                }
            }
            val json = httpGetJson(url)
            val apiStatus = json.optString("status")
            if (apiStatus != "OK" && apiStatus != "ZERO_RESULTS") {
                val err = json.optString("error_message").ifBlank { apiStatus }
                return errorResult("Google Maps search failed: $err")
            }
            val results = json.optJSONArray("results") ?: JSONArray()
            val places = JSONArray()
            for (i in 0 until min(results.length(), limit)) {
                val r = results.optJSONObject(i) ?: continue
                val loc = r.optJSONObject("geometry")?.optJSONObject("location") ?: continue
                val lat = loc.optDouble("lat", Double.NaN)
                val lng = loc.optDouble("lng", Double.NaN)
                if (lat.isNaN() || lng.isNaN()) continue
                val name = r.optString("name").trim()
                val address = r.optString("formatted_address").trim()
                val placeId = r.optString("place_id").trim()
                val rating = if (r.has("rating")) r.optDouble("rating") else null
                val mapsUrl = if (placeId.isNotBlank()) {
                    "https://www.google.com/maps/search/?api=1&query=${Uri.encode("$name $address")}&query_place_id=${Uri.encode(placeId)}"
                } else {
                    "https://www.google.com/maps/search/?api=1&query=${Uri.encode("$name $address")}"
                }
                places.put(JSONObject().apply {
                    put("name", name)
                    put("address", address)
                    put("lat", lat)
                    put("lng", lng)
                    put("place_id", placeId)
                    rating?.let { put("rating", it) }
                    put("map_url", mapsUrl)
                })
            }
            if (places.length() == 0) {
                return errorResult("No place found for '$cleanQuery'.")
            }
            val top = places.getJSONObject(0)
            val nearNote = origin?.let { " near ${formatLatLng(it)}" } ?: ""
            JSONObject().apply {
                put("status", "success")
                put("places", places)
                put("origin", origin?.let { formatLatLng(it) } ?: "")
                put("map_url", top.optString("map_url"))
                put(
                    "message",
                    "Found ${places.length()} result(s) for '$cleanQuery'$nearNote. Top result: ${top.optString("name")} — ${top.optString("address")} (${formatLatLng(LatLng(top.optDouble("lat"), top.optDouble("lng")))})" +
                        (if (top.has("rating")) ", rating ${top.optDouble("rating")}" else "") + "."
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "searchPlaces failed: ${t.message}", t)
            errorResult("Google Maps search failed: ${t.message ?: "network error"}")
        }
    }

    /**
     * Fetches driving/walking/transit directions and stores the active route for turn-by-turn updates.
     * If destinationLat/Lng are absent, destination string is passed to Directions API directly.
     */
    fun buildDirections(
        context: Context,
        destination: String = "",
        destinationLatLng: LatLng? = null,
        destinationPlaceId: String = "",
        originQuery: String = "",
        modeRaw: String = "driving",
        destinationLabel: String = ""
    ): JSONObject {
        val key = apiKey(context)
        if (key.isBlank()) return errorResult(missingKeyMessage(), "error")
        val mode = when (modeRaw.trim().lowercase(Locale.ROOT)) {
            "walk", "walking", "pedestrian", "paidal" -> "walking"
            "bicycle", "bicycling", "cycle" -> "bicycling"
            "transit", "bus", "train", "metro" -> "transit"
            else -> "driving"
        }
        val originPoint = if (originQuery.isBlank()) currentLocation(context) else null
        val originParam = when {
            originQuery.isNotBlank() -> originQuery.trim()
            originPoint != null -> formatLatLng(originPoint)
            else -> return errorResult(
                "Current location unavailable and no origin was given. Enable location or say the starting place.",
                "error"
            )
        }
        val destinationParam = when {
            destinationPlaceId.isNotBlank() -> "place_id:${destinationPlaceId.trim()}"
            destinationLatLng != null -> formatLatLng(destinationLatLng)
            destination.isNotBlank() -> destination.trim()
            else -> return errorResult("Destination is required for directions.")
        }
        val label = destinationLabel.ifBlank {
            when {
                destination.isNotBlank() -> destination.trim()
                destinationLatLng != null -> formatLatLng(destinationLatLng)
                else -> "destination"
            }
        }
        return try {
            val url = buildString {
                append("https://maps.googleapis.com/maps/api/directions/json?origin=")
                append(Uri.encode(originParam))
                append("&destination=")
                append(Uri.encode(destinationParam))
                append("&mode=").append(mode)
                append("&alternatives=true&language=en&key=")
                append(Uri.encode(key))
            }
            val json = httpGetJson(url)
            val apiStatus = json.optString("status")
            if (apiStatus != "OK") {
                val err = json.optString("error_message").ifBlank { apiStatus }
                return errorResult("Directions failed: $err")
            }
            val routes = json.optJSONArray("routes") ?: JSONArray()
            val route = routes.optJSONObject(0) ?: return errorResult("No route found to '$label'.")
            val legs = route.optJSONArray("legs") ?: JSONArray()
            val leg = legs.optJSONObject(0) ?: return errorResult("No route legs found to '$label'.")
            val distanceText = leg.optJSONObject("distance")?.optString("text").orEmpty()
            val durationText = leg.optJSONObject("duration")?.optString("text").orEmpty()
            val endAddress = leg.optString("end_address").trim()
            val stepsJson = leg.optJSONArray("steps") ?: JSONArray()
            val steps = mutableListOf<RouteStep>()
            val turnList = JSONArray()
            for (i in 0 until stepsJson.length()) {
                val s = stepsJson.optJSONObject(i) ?: continue
                val startObj = s.optJSONObject("start_location")
                val endObj = s.optJSONObject("end_location")
                if (startObj == null || endObj == null) continue
                val start = LatLng(startObj.optDouble("lat"), startObj.optDouble("lng"))
                val end = LatLng(endObj.optDouble("lat"), endObj.optDouble("lng"))
                val instruction = stripHtml(s.optString("html_instructions"))
                val dist = s.optJSONObject("distance")?.optString("text").orEmpty()
                val maneuver = s.optString("maneuver")
                steps += RouteStep(
                    instruction = instruction,
                    distanceText = dist,
                    maneuver = maneuver,
                    start = start,
                    end = end
                )
                turnList.put(JSONObject().apply {
                    put("step", i + 1)
                    put("instruction", instruction)
                    put("distance", dist)
                    if (maneuver.isNotBlank()) put("maneuver", maneuver)
                })
            }
            if (steps.isEmpty()) return errorResult("Directions returned no usable steps for '$label'.")

            val originEncoded = if (originPoint != null && originQuery.isBlank()) {
                formatLatLng(originPoint)
            } else originParam
            val destEncoded = when {
                destinationLatLng != null -> formatLatLng(destinationLatLng)
                destinationPlaceId.isNotBlank() -> destinationPlaceId.trim()
                destination.isNotBlank() -> destination.trim()
                else -> formatLatLng(steps.last().end)
            }
            val mapUrl = buildString {
                append("https://www.google.com/maps/dir/?api=1&origin=")
                append(Uri.encode(originEncoded))
                append("&destination=")
                append(Uri.encode(destEncoded))
                if (destinationPlaceId.isNotBlank()) {
                    append("&destination_place_id=").append(Uri.encode(destinationPlaceId.trim()))
                }
                append("&travelmode=").append(mode)
                append("&dir_action=navigate")
            }
            val lastEnd = steps.last().end
            val active = ActiveRoute(
                destinationLabel = if (label.isNotBlank()) label else endAddress.ifBlank { "destination" },
                destinationLat = lastEnd.lat,
                destinationLng = lastEnd.lng,
                mode = mode,
                steps = steps,
                distanceText = distanceText,
                durationText = durationText,
                mapUrl = mapUrl
            )
            active.lastAnnouncedAtMs = System.currentTimeMillis()
            activeRoute = active

            val first = steps.first()
            val firstVoice = buildString {
                append("Pehle ").append(first.distanceText.ifBlank { "thodi door" }).append(": ")
                append(first.instruction.ifBlank { "seedha chalein" })
            }
            JSONObject().apply {
                put("status", "success")
                put("destination", active.destinationLabel)
                put("end_address", endAddress)
                put("distance", distanceText)
                put("duration", durationText)
                put("mode", mode)
                put("steps", turnList)
                put("total_steps", steps.size)
                put("map_url", mapUrl)
                put("first_instruction", firstVoice)
                put(
                    "message",
                    "Route ready to ${active.destinationLabel} ($distanceText, $durationText). $firstVoice. Map route opened in Aura's in-app browser."
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "buildDirections failed: ${t.message}", t)
            errorResult("Directions failed: ${t.message ?: "network error"}")
        }
    }

    fun followDestinationPlace(context: Context, placeJson: JSONObject, mode: String = "driving"): JSONObject {
        val name = placeJson.optString("name").trim()
        val address = placeJson.optString("address").trim()
        val placeId = placeJson.optString("place_id").trim()
        val lat = placeJson.optDouble("lat", Double.NaN)
        val lng = placeJson.optDouble("lng", Double.NaN)
        val destLatLng = if (!lat.isNaN() && !lng.isNaN()) LatLng(lat, lng) else null
        return buildDirections(
            context = context,
            destination = listOf(name, address).filter { it.isNotBlank() }.joinToString(", "),
            destinationLatLng = destLatLng,
            destinationPlaceId = placeId,
            modeRaw = mode,
            destinationLabel = name.ifBlank { address }
        )
    }

    fun nextInstructionJson(): JSONObject? {
        val route = activeRoute ?: return null
        val idx = route.currentStepIndex.coerceIn(0, route.steps.lastIndex)
        val step = route.steps[idx]
        return JSONObject().apply {
            put("destination", route.destinationLabel)
            put("step", idx + 1)
            put("total_steps", route.steps.size)
            put("instruction", step.instruction)
            put("distance", step.distanceText)
            put("remaining_distance", route.distanceText)
            put("remaining_duration", route.durationText)
            put("map_url", route.mapUrl)
        }
    }

    fun stopNavigation(): JSONObject {
        activeRoute = null
        return JSONObject().put("status", "success").put("message", "Navigation stopped and map route closed from turn-by-turn tracking.")
    }

    /**
     * Advances the active route when the user reaches the current step's end,
     * detects arrival, and counts off-route occurrences for rerouting.
     */
    fun checkProgress(context: Context): NavUpdate? {
        val route = activeRoute ?: return null
        val loc = currentLocation(context) ?: return null
        val now = System.currentTimeMillis()
        if (now - route.lastAnnouncedAtMs < 4_000L) return null

        val destLat = route.destinationLat
        val destLng = route.destinationLng
        if (destLat != null && destLng != null) {
            val distToDest = haversineMeters(loc, LatLng(destLat, destLng))
            if (distToDest <= 45.0) {
                activeRoute = null
                route.lastAnnouncedAtMs = now
                return NavUpdate(
                    instruction = "Aap apni destination '${route.destinationLabel}' ke paas pahunch gaye hain. Navigation complete.",
                    arrived = true
                )
            }
        }

        val idx = route.currentStepIndex.coerceIn(0, route.steps.lastIndex)
        val step = route.steps[idx]
        val segStart = if (idx == 0) step.start else route.steps[idx - 1].end
        val distToSegment = distToSegmentMeters(loc, segStart, step.end)
        if (idx >= 1 && distToSegment > 180.0) {
            route.offRouteCount++
        } else {
            route.offRouteCount = 0
        }

        if (idx < route.steps.lastIndex && haversineMeters(loc, step.end) <= 45.0) {
            route.currentStepIndex = idx + 1
            route.lastAnnouncedAtMs = now
            route.offRouteCount = 0
            val next = route.steps[idx + 1]
            return NavUpdate(
                instruction = "Ab " + next.distanceText.ifBlank { "aage" } + ": " + next.instruction.ifBlank { "seedha chalte rahein" }
            )
        }

        if (idx == route.steps.lastIndex && haversineMeters(loc, step.end) <= 45.0) {
            activeRoute = null
            route.lastAnnouncedAtMs = now
            return NavUpdate(
                instruction = "Aap apni destination '${route.destinationLabel}' ke paas pahunch gaye hain. Navigation complete.",
                arrived = true
            )
        }
        return null
    }

    fun shouldReroute(): Boolean = (activeRoute?.offRouteCount ?: 0) >= 2

    /** Recomputes the active route from the user's current location after leaving the path. */
    fun reroute(context: Context): JSONObject? {
        val route = activeRoute ?: return null
        val destLat = route.destinationLat
        val destLng = route.destinationLng
        if (destLat == null || destLng == null) return null
        route.offRouteCount = 0
        val res = buildDirections(
            context = context,
            destinationLatLng = LatLng(destLat, destLng),
            modeRaw = route.mode,
            destinationLabel = route.destinationLabel
        )
        return if (res.optString("status") == "success") res else null
    }

    private fun haversineMeters(a: LatLng, b: LatLng): Double {
        val r = 6371000.0
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLng = Math.toRadians(b.lng - a.lng)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLng / 2) * sin(dLng / 2)
        return 2 * r * asin(sqrt(min(1.0, max(0.0, h))))
    }

    /** Approximate point-to-segment distance in meters (equirectangular local projection). */
    private fun distToSegmentMeters(p: LatLng, a: LatLng, b: LatLng): Double {
        val metersPerDegLat = 111_320.0
        val metersPerDegLng = 111_320.0 * cos(Math.toRadians((a.lat + b.lat) / 2.0))
        val ax = 0.0
        val ay = 0.0
        val bx = (b.lng - a.lng) * metersPerDegLng
        val by = (b.lat - a.lat) * metersPerDegLat
        val px = (p.lng - a.lng) * metersPerDegLng
        val py = (p.lat - a.lat) * metersPerDegLat
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        val t = if (lenSq <= 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
        val projX = ax + t * dx
        val projY = ay + t * dy
        val ddx = px - projX
        val ddy = py - projY
        return sqrt(ddx * ddx + ddy * ddy)
    }
}
