package com.example.gemini.data.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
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
        val mapUrl: String,
        val path: List<LatLng> = emptyList()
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
        // OpenStreetMap (Nominatim + OSRM) fallback works without any API key.
        return true
    }

    private fun apiKey(context: Context): String {
        runCatching { JarvisPreferences.init(context) }
        return JarvisPreferences.mapsApiKey.value.trim()
    }

    private fun httpGetString(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AuraVoiceMode/1.0 (Android; OpenStreetMap navigation fallback)")
            .header("Accept", "application/json")
            .get()
            .build()
        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${body.take(160)}")
            }
            return body
        }
    }

    private fun httpGetJson(url: String): JSONObject = JSONObject(httpGetString(url))

    private fun formatLatLng(p: LatLng): String =
        String.format(Locale.US, "%.6f,%.6f", p.lat, p.lng)

    @Volatile
    private var liveLocation: LatLng? = null
    @Volatile
    private var liveLocationAtMs: Long = 0L
    private var locationManagerRef: LocationManager? = null
    private var locationListenerRef: LocationListener? = null

    /** Starts live GPS/network location updates for turn-by-turn tracking. No-op without location permission. */
    @SuppressLint("MissingPermission")
    fun startLiveTracking(context: Context) {
        if (locationListenerRef != null) return
        val app = context.applicationContext
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        val fine = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return
        val providers = mutableListOf<String>()
        if (fine && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
            providers.add(LocationManager.GPS_PROVIDER)
        }
        if (coarse && runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
            providers.add(LocationManager.NETWORK_PROVIDER)
        }
        if (runCatching { lm.isProviderEnabled(LocationManager.PASSIVE_PROVIDER) }.getOrDefault(false)) {
            providers.add(LocationManager.PASSIVE_PROVIDER)
        }
        if (providers.isEmpty()) return
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                liveLocation = LatLng(location.latitude, location.longitude)
                liveLocationAtMs = if (location.time > 0L) location.time else System.currentTimeMillis()
            }
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        try {
            for (p in providers) {
                lm.requestLocationUpdates(p, 1500L, 4f, listener, android.os.Looper.getMainLooper())
            }
            locationManagerRef = lm
            locationListenerRef = listener
            val seed = providers.mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }.maxByOrNull { it.time }
            if (seed != null) {
                liveLocation = LatLng(seed.latitude, seed.longitude)
                liveLocationAtMs = if (seed.time > 0L) seed.time else System.currentTimeMillis()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "startLiveTracking failed: ${t.message}")
        }
    }

    fun stopLiveTracking() {
        val lm = locationManagerRef
        val listener = locationListenerRef
        if (lm != null && listener != null) {
            runCatching { lm.removeUpdates(listener) }
        }
        locationManagerRef = null
        locationListenerRef = null
    }

    @SuppressLint("MissingPermission")
    fun currentLocation(context: Context): LatLng? {
        val live = liveLocation
        val liveFresh = live != null && (liveLocationAtMs <= 0L || System.currentTimeMillis() - liveLocationAtMs <= 30_000L)
        if (liveFresh) return live
        return runCatching {
            val app = context.applicationContext
            val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@runCatching live
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            val best = providers.mapNotNull { p ->
                runCatching { lm.getLastKnownLocation(p) }.getOrNull()
            }.maxByOrNull { it.time } ?: return@runCatching live
            LatLng(best.latitude, best.longitude)
        }.getOrNull()
    }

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
        "Open-source OpenStreetMap navigation (no API key needed) is temporarily unavailable. Check your internet connection or Location permission and try again."

    fun searchPlaces(context: Context, query: String, limit: Int = 3): JSONObject {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return errorResult("Search query cannot be empty.")
        val key = apiKey(context)
        if (key.isBlank()) return searchPlacesOsm(context, cleanQuery, limit)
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
                val fallback = searchPlacesOsm(context, cleanQuery, limit)
                if (fallback.optString("status") == "success") return fallback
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
                    put("source", "google")
                })
            }
            if (places.length() == 0) {
                val fallback = searchPlacesOsm(context, cleanQuery, limit)
                if (fallback.optString("status") == "success") return fallback
                return errorResult("No place found for '$cleanQuery'.")
            }
            val top = places.getJSONObject(0)
            val nearNote = origin?.let { " near ${formatLatLng(it)}" } ?: ""
            JSONObject().apply {
                put("status", "success")
                put("source", "google")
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
            val fallback = searchPlacesOsm(context, cleanQuery, limit)
            if (fallback.optString("status") == "success") return fallback
            errorResult("Google Maps search failed: ${t.message ?: "network error"}")
        }
    }

    private fun osmAddress(obj: JSONObject): String {
        val display = obj.optString("display_name").trim()
        if (display.isNotBlank()) return display
        val addr = obj.optJSONObject("address")
        if (addr != null) {
            val parts = listOf(
                addr.optString("road"),
                addr.optString("suburb"),
                addr.optString("city"),
                addr.optString("state"),
                addr.optString("postcode")
            ).filter { it.isNotBlank() }
            if (parts.isNotEmpty()) return parts.joinToString(", ")
        }
        return obj.optString("name").trim()
    }

    private fun searchPlacesOsm(context: Context, cleanQuery: String, limit: Int): JSONObject {
        return try {
            val url = buildString {
                append("https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&limit=")
                append(limit.coerceIn(1, 5))
                append("&q=")
                append(Uri.encode(cleanQuery))
            }
            val arr = JSONArray(httpGetString(url))
            val places = JSONArray()
            val origin = currentLocation(context)
            for (i in 0 until min(arr.length(), limit)) {
                val r = arr.optJSONObject(i) ?: continue
                val lat = r.optString("lat").toDoubleOrNull() ?: continue
                val lng = r.optString("lon").toDoubleOrNull() ?: continue
                val display = r.optString("display_name").trim()
                val name = r.optString("name").trim().ifBlank { display.substringBefore(",").trim() }
                val address = display.ifBlank { name }
                val osmType = r.optString("osm_type").trim()
                val osmId = r.optString("osm_id").trim()
                val placeId = if (osmId.isNotBlank()) "${osmType.ifBlank { "osm" }}:$osmId" else ""
                val mapUrl = "https://www.openstreetmap.org/?mlat=$lat&mlon=$lng#map=16/$lat/$lng"
                places.put(JSONObject().apply {
                    put("name", name)
                    put("address", address)
                    put("lat", lat)
                    put("lng", lng)
                    put("place_id", placeId)
                    put("map_url", mapUrl)
                    put("source", "osm")
                })
            }
            if (places.length() == 0) {
                return errorResult("No place found for '$cleanQuery'.")
            }
            val top = places.getJSONObject(0)
            val nearNote = origin?.let { " near ${formatLatLng(it)}" } ?: ""
            JSONObject().apply {
                put("status", "success")
                put("source", "osm")
                put("places", places)
                put("origin", origin?.let { formatLatLng(it) } ?: "")
                put("map_url", top.optString("map_url"))
                put(
                    "message",
                    "Found ${places.length()} result(s) for '$cleanQuery'$nearNote (OpenStreetMap). Top result: ${top.optString("name")} — ${top.optString("address")}"
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "searchPlacesOsm failed: ${t.message}", t)
            errorResult("OpenStreetMap search failed: ${t.message ?: "network error"}")
        }
    }

    /** Nominatim geocode fallback: returns (lat/lng, display label). */
    private fun geocodeOsm(query: String): Pair<LatLng, String>? {
        val clean = query.trim()
        if (clean.isBlank()) return null
        return try {
            val url = buildString {
                append("https://nominatim.openstreetmap.org/search?format=jsonv2&limit=1&q=")
                append(Uri.encode(clean))
            }
            val arr = JSONArray(httpGetString(url))
            val first = arr.optJSONObject(0) ?: return null
            val lat = first.optString("lat").toDoubleOrNull() ?: return null
            val lng = first.optString("lon").toDoubleOrNull() ?: return null
            val label = first.optString("display_name").trim().ifBlank { clean }
            LatLng(lat, lng) to label
        } catch (t: Throwable) {
            Log.w(TAG, "geocodeOsm failed for '$clean': ${t.message}")
            null
        }
    }

    private fun formatDistance(meters: Double): String {
        return if (meters >= 1000.0) {
            String.format(Locale.US, "%.1f km", meters / 1000.0)
        } else {
            "${meters.coerceAtLeast(0.0).toInt()} m"
        }
    }

    private fun formatDuration(seconds: Double): String {
        val totalMin = (seconds / 60.0).coerceAtLeast(0.0).toInt()
        return if (totalMin >= 60) "${totalMin / 60} h ${totalMin % 60} min" else "$totalMin min"
    }

    private fun osrmInstruction(step: JSONObject): String {
        val maneuver = step.optJSONObject("maneuver")
        val type = maneuver?.optString("type").orEmpty().lowercase(Locale.ROOT)
        val modifier = maneuver?.optString("modifier").orEmpty().lowercase(Locale.ROOT)
        val road = step.optString("name").trim().ifBlank { step.optString("ref").trim() }
        val onRoad = if (road.isNotBlank()) " on $road" else ""
        val dir = when (modifier) {
            "left", "slight left", "sharp left" -> "left"
            "right", "slight right", "sharp right" -> "right"
            "straight", "uturn" -> modifier
            else -> ""
        }
        return when (type) {
            "depart" -> if (road.isNotBlank()) "Start$onRoad" else "Start"
            "arrive" -> "Arrive at destination"
            "turn", "end of road", "new name", "continue", "merge", "fork", "roundabout", "rotary" -> {
                when {
                    type == "roundabout" || type == "rotary" -> "Take the roundabout$onRoad"
                    type == "fork" && dir.isNotBlank() -> "Keep $dir$onRoad"
                    dir.isNotBlank() && dir != "straight" -> "Turn $dir$onRoad"
                    else -> if (road.isNotBlank()) "Continue on $road" else "Continue straight"
                }
            }
            "on ramp", "off ramp" -> "Take the ramp$onRoad"
            else -> if (road.isNotBlank()) "Continue on $road" else "Continue"
        }
    }

    private fun buildDirectionsOsm(
        context: Context,
        destination: String,
        destinationLatLng: LatLng?,
        originQuery: String,
        mode: String,
        label: String
    ): JSONObject {
        val originPoint = if (originQuery.isBlank()) currentLocation(context) else null
        val resolvedOrigin: LatLng = when {
            originPoint != null -> originPoint
            originQuery.isNotBlank() -> geocodeOsm(originQuery)?.first
            else -> null
        } ?: return errorResult(
            "Current location unavailable and no origin was given. Enable location or say the starting place."
        )
        val resolvedDest: LatLng = when {
            destinationLatLng != null -> destinationLatLng
            destination.isNotBlank() -> geocodeOsm(destination)?.first
            else -> null
        } ?: return errorResult("Destination '$label' OpenStreetMap par locate nahi ho paaya. Jagah ka poora naam (jaise city/sector) bolo ya internet check karo — API key ki zaroorat nahi hai.")
        val profile = when (mode) {
            "walking" -> "foot"
            "bicycling" -> "bike"
            else -> "driving"
        }
        return try {
            val coords = String.format(Locale.US, "%.6f,%.6f", resolvedOrigin.lng, resolvedOrigin.lat) + ";" +
                String.format(Locale.US, "%.6f,%.6f", resolvedDest.lng, resolvedDest.lat)
            val query = "?overview=full&geometries=geojson&steps=true&alternatives=false"
            val urls = when (profile) {
                "foot" -> listOf(
                    "https://routing.openstreetmap.de/routed-foot/route/v1/foot/$coords$query",
                    "https://router.project-osrm.org/route/v1/driving/$coords$query"
                )
                "bike" -> listOf(
                    "https://routing.openstreetmap.de/routed-bike/route/v1/bike/$coords$query",
                    "https://router.project-osrm.org/route/v1/driving/$coords$query"
                )
                else -> listOf("https://router.project-osrm.org/route/v1/driving/$coords$query")
            }
            var json: JSONObject? = null
            var lastError: String? = null
            for (url in urls) {
                val attempt = runCatching { httpGetJson(url) }.getOrElse { e ->
                    lastError = e.message ?: "network error"
                    null
                } ?: continue
                if (attempt.optString("code") == "Ok") {
                    json = attempt
                    break
                }
                lastError = attempt.optString("message").ifBlank { attempt.optString("code") }
            }
            val routeJson = json ?: return errorResult("OpenStreetMap directions failed: ${lastError ?: "network error"}")
            val routes = routeJson.optJSONArray("routes") ?: JSONArray()
            val route = routes.optJSONObject(0) ?: return errorResult("No route found to '$label' (OpenStreetMap).")
            val totalMeters = route.optDouble("distance", 0.0)
            val totalSeconds = route.optDouble("duration", 0.0)
            val distanceText = formatDistance(totalMeters)
            val durationText = formatDuration(totalSeconds)
            val legs = route.optJSONArray("legs") ?: JSONArray()
            val leg = legs.optJSONObject(0) ?: return errorResult("No route legs found to '$label' (OpenStreetMap).")
            val stepsJson = leg.optJSONArray("steps") ?: JSONArray()
            val steps = mutableListOf<RouteStep>()
            val turnList = JSONArray()
            var cursor = resolvedOrigin
            for (i in 0 until stepsJson.length()) {
                val s = stepsJson.optJSONObject(i) ?: continue
                val stepDist = s.optDouble("distance", 0.0)
                val instruction = osrmInstruction(s)
                val maneuver = s.optJSONObject("maneuver")?.optString("type").orEmpty()
                val geom = s.optJSONObject("geometry")?.optJSONArray("coordinates")
                val start: LatLng
                val end: LatLng
                if (geom != null && geom.length() > 0) {
                    val c0 = geom.optJSONArray(0)
                    val c1 = geom.optJSONArray(geom.length() - 1)
                    start = if (c0 != null && c0.length() >= 2) LatLng(c0.optDouble(1), c0.optDouble(0)) else cursor
                    end = if (c1 != null && c1.length() >= 2) LatLng(c1.optDouble(1), c1.optDouble(0)) else cursor
                } else {
                    val locArr = s.optJSONObject("maneuver")?.optJSONArray("location")
                    val p = if (locArr != null && locArr.length() >= 2) LatLng(locArr.optDouble(1), locArr.optDouble(0)) else cursor
                    start = p
                    end = p
                }
                val distText = formatDistance(stepDist)
                steps += RouteStep(
                    instruction = instruction,
                    distanceText = distText,
                    maneuver = maneuver,
                    start = start,
                    end = end
                )
                turnList.put(JSONObject().apply {
                    put("step", i + 1)
                    put("instruction", instruction)
                    put("distance", distText)
                    if (maneuver.isNotBlank()) put("maneuver", maneuver)
                })
                cursor = end
            }
            if (steps.isEmpty()) {
                steps += RouteStep(
                    instruction = "Continue to ${label.ifBlank { "destination" }}",
                    distanceText = distanceText,
                    maneuver = "depart",
                    start = resolvedOrigin,
                    end = resolvedDest
                )
                turnList.put(JSONObject().apply {
                    put("step", 1)
                    put("instruction", steps.first().instruction)
                    put("distance", distanceText)
                    put("maneuver", "depart")
                })
            }
            val path = mutableListOf<LatLng>()
            val routeCoords = route.optJSONObject("geometry")?.optJSONArray("coordinates")
            if (routeCoords != null) {
                for (i in 0 until routeCoords.length()) {
                    val pair = routeCoords.optJSONArray(i) ?: continue
                    if (pair.length() >= 2) {
                        path += LatLng(pair.optDouble(1), pair.optDouble(0))
                    }
                }
            }
            val endLat = destinationLatLng?.lat ?: cursor.lat
            val endLng = destinationLatLng?.lng ?: cursor.lng
            val destLabel = if (label.isNotBlank()) label else destination.ifBlank { "destination" }
            val mapEngine = when (profile) {
                "foot" -> "foot"
                "bike" -> "bike"
                else -> "car"
            }
            val mapUrl = buildString {
                append("https://www.openstreetmap.org/directions?engine=fossgis_osrm_")
                append(mapEngine)
                append("&route=")
                append(String.format(Locale.US, "%.6f,%.6f", resolvedOrigin.lat, resolvedOrigin.lng))
                append("%3B")
                append(String.format(Locale.US, "%.6f,%.6f", resolvedDest.lat, resolvedDest.lng))
            }
            val active = ActiveRoute(
                destinationLabel = destLabel,
                destinationLat = endLat,
                destinationLng = endLng,
                mode = mode,
                steps = steps,
                distanceText = distanceText,
                durationText = durationText,
                mapUrl = mapUrl,
                path = path
            )
            active.lastAnnouncedAtMs = System.currentTimeMillis()
            activeRoute = active
            startLiveTracking(context)
            val first = steps.first()
            val firstVoice = buildString {
                append("Pehle ").append(first.distanceText.ifBlank { "thodi door" }).append(": ")
                append(first.instruction.ifBlank { "seedha chalein" })
            }
            JSONObject().apply {
                put("status", "success")
                put("source", "osm")
                put("destination", active.destinationLabel)
                put("distance", distanceText)
                put("duration", durationText)
                put("mode", mode)
                put("steps", turnList)
                put("total_steps", steps.size)
                put("map_url", mapUrl)
                put("first_instruction", firstVoice)
                put(
                    "message",
                    "Route ready to ${active.destinationLabel} ($distanceText, $durationText) via OpenStreetMap. $firstVoice. Map route opened in Aura's in-app browser."
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "buildDirectionsOsm failed: ${t.message}", t)
            errorResult("OpenStreetMap directions failed: ${t.message ?: "network error"}")
        }
    }

    /**
     * Fetches driving/walking/transit directions and stores the active route for turn-by-turn updates.
     * Uses Google Directions when an API key is configured, and automatically falls back to open-source
     * OpenStreetMap Nominatim + OSRM routing when the key is missing or Google fails.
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
        val mode = when (modeRaw.trim().lowercase(Locale.ROOT)) {
            "walk", "walking", "pedestrian", "paidal" -> "walking"
            "bicycle", "bicycling", "cycle" -> "bicycling"
            "transit", "bus", "train", "metro" -> "transit"
            else -> "driving"
        }
        val fallbackLabel = destinationLabel.ifBlank {
            when {
                destination.isNotBlank() -> destination.trim()
                destinationLatLng != null -> formatLatLng(destinationLatLng)
                else -> "destination"
            }
        }
        if (key.isBlank()) {
            return buildDirectionsOsm(
                context = context,
                destination = destination,
                destinationLatLng = destinationLatLng,
                originQuery = originQuery,
                mode = mode,
                label = fallbackLabel
            )
        }
        val originPoint = if (originQuery.isBlank()) currentLocation(context) else null
        val originParam = when {
            originQuery.isNotBlank() -> originQuery.trim()
            originPoint != null -> formatLatLng(originPoint)
            else -> return errorResult(
                "Current location unavailable and no origin was given. Enable location or say the starting place."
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
                val fallback = buildDirectionsOsm(
                    context = context,
                    destination = destination,
                    destinationLatLng = destinationLatLng,
                    originQuery = originQuery,
                    mode = mode,
                    label = fallbackLabel
                )
                if (fallback.optString("status") == "success") return fallback
                val osmErr = fallback.optString("message").trim()
                if (osmErr.isNotBlank()) {
                    return errorResult("$osmErr (Google Directions fallback: $err)")
                }
                return errorResult("Directions failed: $err")
            }
            val routes = json.optJSONArray("routes") ?: JSONArray()
            val route = routes.optJSONObject(0)
                ?: return buildDirectionsOsm(
                    context, destination, destinationLatLng, originQuery, mode, fallbackLabel
                ).takeIf { it.optString("status") == "success" }
                    ?: errorResult("No route found to '$label'.")
            val legs = route.optJSONArray("legs") ?: JSONArray()
            val leg = legs.optJSONObject(0)
                ?: return buildDirectionsOsm(
                    context, destination, destinationLatLng, originQuery, mode, fallbackLabel
                ).takeIf { it.optString("status") == "success" }
                    ?: errorResult("No route legs found to '$label'.")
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
            if (steps.isEmpty()) {
                return buildDirectionsOsm(
                    context, destination, destinationLatLng, originQuery, mode, fallbackLabel
                ).takeIf { it.optString("status") == "success" }
                    ?: errorResult("Directions returned no usable steps for '$label'.")
            }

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
            val path = mutableListOf<LatLng>()
            val overviewPolyline = route.optJSONObject("overview_polyline")?.optString("points").orEmpty()
            if (overviewPolyline.isNotBlank()) {
                runCatching { decodePolyline(overviewPolyline) }.getOrNull()?.let { path.addAll(it) }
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
                mapUrl = mapUrl,
                path = path
            )
            active.lastAnnouncedAtMs = System.currentTimeMillis()
            activeRoute = active
            startLiveTracking(context)

            val first = steps.first()
            val firstVoice = buildString {
                append("Pehle ").append(first.distanceText.ifBlank { "thodi door" }).append(": ")
                append(first.instruction.ifBlank { "seedha chalein" })
            }
            JSONObject().apply {
                put("status", "success")
                put("source", "google")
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
            val fallback = runCatching {
                buildDirectionsOsm(
                    context = context,
                    destination = destination,
                    destinationLatLng = destinationLatLng,
                    originQuery = originQuery,
                    mode = mode,
                    label = fallbackLabel
                )
            }.getOrNull()
            if (fallback != null && fallback.optString("status") == "success") return fallback
            errorResult("Directions failed: ${t.message ?: "network error"}")
        }
    }

    private fun decodePolyline(encoded: String): List<LatLng> {
        val poly = ArrayList<LatLng>()
        var index = 0
        var lat = 0
        var lng = 0
        while (index < encoded.length) {
            var b: Int
            var shift = 0
            var result = 0
            do {
                if (index >= encoded.length) break
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lat += dLat
            shift = 0
            result = 0
            do {
                if (index >= encoded.length) break
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lng += dLng
            poly.add(LatLng(lat / 1E5, lng / 1E5))
        }
        return poly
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
        stopLiveTracking()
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
                stopLiveTracking()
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
            stopLiveTracking()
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
