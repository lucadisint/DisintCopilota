package it.disint.copilota.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Geocoder
import android.media.MediaMetadataRetriever
import it.disint.copilota.car.CopilotaCarUtils
import it.disint.copilota.car.GpsSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.*
import kotlin.random.Random

data class FuelPrice(val fuel: String, val self: Double?, val servito: Double?) {
    val best: Double? get() = self ?: servito
}

data class FuelStation(
    val brand: String,
    val name: String,
    val address: String,
    val city: String,
    val distKm: Double,
    val lat: Double,
    val lng: Double,
    val updated: String,
    val isHighway: Boolean,
    val prices: Map<String, FuelPrice>,
    val routeTag: String = "",
    val detourKm: Double? = null
) {
    fun priceFor(fuel: String): Double? {
        val exact = prices[fuel]?.best
        if (exact != null) return exact
        return prices.entries.firstOrNull { it.key.equals(fuel, ignoreCase = true) }?.value?.best
    }
}

data class Fuel30Comparison(
    val fuel: String,
    val radiusKm: Int,
    val totalZoneCount: Int,
    val totalHighwayCount: Int,
    val bestZone: FuelStation?,
    val bestHighway: FuelStation?,
    val allZoneSorted: List<FuelStation>,
    val allAheadByDistance: List<FuelStation> = emptyList(),
    val scopeLabel: String = "IN ZONA",
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val diffPerLiter: Double?
        get() {
            val z = bestZone?.priceFor(fuel) ?: return null
            val h = bestHighway?.priceFor(fuel) ?: return null
            return h - z
        }

    val savings50L: Int?
        get() = diffPerLiter?.let { (it * 50.0).roundToInt() }
}

data class RouteOption(
    val label: String,
    val minutes: Int,
    val distanceKm: Double,
    val isHighway: Boolean,
    val polyline: List<Pair<Double, Double>> = emptyList()
)

data class RouteComparison(
    val dest: SavedDestination,
    val highway: RouteOption?,
    val alternative: RouteOption?,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val fromMaps: Boolean = false
) {
    val deltaMinutes: Int?
        get() {
            val h = highway ?: return null
            val a = alternative ?: return null
            return a.minutes - h.minutes
        }

    val recommendAlternative: Boolean
        get() {
            val h = highway ?: return alternative != null
            val a = alternative ?: return false
            // Consiglia statale se è più veloce o costa al massimo +6 min risparmiando il pedaggio
            return a.minutes <= h.minutes + 6
        }

    val bestPolyline: List<Pair<Double, Double>>
        get() = (highway?.polyline?.takeIf { it.size >= 2 })
            ?: (alternative?.polyline?.takeIf { it.size >= 2 })
            ?: emptyList()
}

data class DrivingConditions(
    val tempC: Double,
    val windKmh: Int,
    val gustKmh: Int,
    val visibilityKm: Double,
    val weatherDesc: String,
    val windAlert: Boolean,
    val iceRisk: Boolean,
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class CamItem(
    val name: String,
    val url: String,
    val zoneTitle: String,
    val noRef: Boolean = false,
    val distKm: Double = 0.0,
    val aheadTag: String = "",
    val isMp4: Boolean = false
)

object CopilotaApi {
    private const val BASE_CARB = "https://www.disint.it/carburanti/"
    private const val BASE_WEBCAM = "https://www.disint.it/webcam/"
    private const val VALHALLA_URL = "https://valhalla1.openstreetmap.de/route"

    private val HWY_REGEX = Regex(
        """\b(autostrad\w*|area\s+di\s+servizio|a\.d\.s\.|ads\b|a[1-9]\d?\b|diramazione|tangenziale)\b""",
        RegexOption.IGNORE_CASE
    )

    // Cache geocoding meta letta da Google Maps per evitare chiamate ripetute
    @Volatile
    private var cachedMapsQuery: String? = null
    @Volatile
    private var cachedMapsDest: SavedDestination? = null

    private fun httpGet(urlStr: String, timeoutMs: Int = 9000): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            setRequestProperty("User-Agent", "DisintCopilota/1.3 (AndroidAuto)")
        }
        return try {
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostJson(urlStr: String, jsonBody: String, timeoutMs: Int = 10000): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("User-Agent", "DisintCopilota/1.3 (AndroidAuto)")
        }
        return try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(jsonBody) }
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun detectHighway(name: String, address: String): Boolean {
        val full = "$name $address"
        return HWY_REGEX.containsMatchIn(full) ||
            (full.contains("km ", ignoreCase = true) && full.contains("dir.", ignoreCase = true))
    }

    /**
     * Se Google Maps ha una navigazione attiva con nome destinazione leggibile,
     * la geocodifica (con cache) per usarla automaticamente come Punto B!
     */
    suspend fun resolveActiveDestination(ctx: Context, gps: GpsSnapshot): Pair<SavedDestination?, Boolean> {
        val mapsNav = MapsNavSync.getActive(ctx)
        if (mapsNav != null && mapsNav.destination.length >= 3) {
            val q = mapsNav.destination.trim()
            if (q.equals(cachedMapsQuery, ignoreCase = true) && cachedMapsDest != null) {
                return cachedMapsDest to true
            }
            val found = searchPlaces(ctx, q, gps.lat, gps.lng).firstOrNull()
            if (found != null) {
                val dest = SavedDestination(
                    name = q,
                    subtitle = "Da Google Maps · ${found.subtitle}",
                    lat = found.lat,
                    lng = found.lng
                )
                cachedMapsQuery = q
                cachedMapsDest = dest
                return dest to true
            }
        }
        return CopilotaPrefs.getActiveDestination(ctx) to false
    }

    /**
     * Cerca distributori COMODI:
     * - Se c'è un percorso A->B (con polyline o meta): filtra solo distributori LUNGO IL CORRIDOIO AVANTI (mai alle spalle!)
     * - Se in movimento senza meta: filtra nel cono anteriore (±65° dalla direzione reale) + immediati (<= 3 km)
     * - Se fermo senza meta: raggio comodo <= 12 km (mai 27 km fuori mano come Busalla!)
     */
    suspend fun fetchFuel30Comparison(
        gps: GpsSnapshot,
        fuel: String,
        radiusKm: Int = 25,
        activeDest: SavedDestination? = null,
        routePolyline: List<Pair<Double, Double>> = emptyList()
    ): Fuel30Comparison = withContext(Dispatchers.IO) {
        val queryRadius = when {
            activeDest != null -> 30
            gps.hasValidBearing -> 24
            else -> 15
        }
        val raw = httpGet("${BASE_CARB}api.php?action=search&lat=${gps.lat}&lng=${gps.lng}&radius=$queryRadius", 11000)
            ?: return@withContext Fuel30Comparison(fuel, queryRadius, 0, 0, null, null, emptyList(), emptyList(), "OFFLINE")

        val stations = mutableListOf<FuelStation>()
        try {
            val j = JSONObject(raw)
            val arr = j.optJSONArray("stations")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.getJSONObject(i)
                    val pObj = s.optJSONObject("p") ?: continue
                    val pMap = mutableMapOf<String, FuelPrice>()
                    val keys = pObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val po = pObj.optJSONObject(k) ?: continue
                        val self = if (po.has("s") && !po.isNull("s")) po.optDouble("s") else null
                        val serv = if (po.has("v") && !po.isNull("v")) po.optDouble("v") else null
                        if (self != null || serv != null) {
                            pMap[k] = FuelPrice(k, self, serv)
                        }
                    }
                    val name = s.optString("n", "")
                    val addr = s.optString("a", "")
                    val sLat = s.optDouble("la", 0.0)
                    val sLng = s.optDouble("ln", 0.0)
                    val realDist = if (sLat != 0.0 && sLng != 0.0) {
                        CopilotaCarUtils.haversineKm(gps.lat, gps.lng, sLat, sLng)
                    } else {
                        s.optDouble("dist", 0.0)
                    }
                    stations.add(
                        FuelStation(
                            brand = s.optString("b", "Indipendente"),
                            name = name,
                            address = addr,
                            city = s.optString("c", ""),
                            distKm = realDist,
                            lat = sLat,
                            lng = sLng,
                            updated = s.optString("d", ""),
                            isHighway = detectHighway(name, addr),
                            prices = pMap
                        )
                    )
                }
            }
        } catch (_: Exception) {}

        val withFuel = stations.filter { it.priceFor(fuel) != null }
        val (filtered, scopeLabel) = filterConvenientStations(withFuel, gps, activeDest, routePolyline)

        val hwy = filtered.filter { it.isHighway }.sortedBy { it.priceFor(fuel) }
        val zone = filtered.filterNot { it.isHighway }.sortedBy { it.priceFor(fuel) }
        val byDist = filtered.sortedBy { it.distKm }

        Fuel30Comparison(
            fuel = fuel,
            radiusKm = queryRadius,
            totalZoneCount = zone.size,
            totalHighwayCount = hwy.size,
            bestZone = zone.firstOrNull(),
            bestHighway = hwy.firstOrNull(),
            allZoneSorted = zone.take(10),
            allAheadByDistance = byDist.take(10),
            scopeLabel = scopeLabel,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun filterConvenientStations(
        all: List<FuelStation>,
        gps: GpsSnapshot,
        dest: SavedDestination?,
        polyline: List<Pair<Double, Double>>
    ): Pair<List<FuelStation>, String> {
        if (all.isEmpty()) return emptyList<FuelStation>() to "NESSUN DATO"

        // 1) MODALITÀ CORRIDOIO PERCORSO (se abbiamo una polyline A -> B)
        if (dest != null && polyline.size >= 2) {
            val carIdx = closestPolylineIndex(gps.lat, gps.lng, polyline)
            val aheadPoly = polyline.subList(carIdx.coerceAtLeast(0), polyline.size)
            val scored = all.mapNotNull { st ->
                if (st.lat == 0.0 || st.lng == 0.0) return@mapNotNull null
                val (detour, idx) = minDistanceToPolylineKm(st.lat, st.lng, aheadPoly)
                val isVeryClose = st.distKm <= 2.5
                if (detour <= 3.5 || isVeryClose) {
                    val tag = when {
                        isVeryClose -> "Vicino"
                        detour <= 1.5 -> "Sul tragitto"
                        else -> String.format(Locale.ITALY, "Dev. %.1f km", detour)
                    }
                    st.copy(routeTag = tag, detourKm = detour) to idx
                } else null
            }
            if (scored.size >= 2) {
                return scored.map { it.first } to "SUL TRAGITTO → ${dest.name.uppercase().take(14)}"
            }
            // Allarga leggermente il corridoio a 6 km (comunque MAI alle spalle!)
            val wider = all.mapNotNull { st ->
                if (st.lat == 0.0 || st.lng == 0.0) return@mapNotNull null
                val (detour, _) = minDistanceToPolylineKm(st.lat, st.lng, aheadPoly)
                if (detour <= 6.0 || st.distKm <= 3.5) {
                    val tag = if (detour <= 2.0) "Sul tragitto" else String.format(Locale.ITALY, "Dev. %.1f km", detour)
                    st.copy(routeTag = tag, detourKm = detour)
                } else null
            }
            if (wider.isNotEmpty()) {
                return wider to "VERSO ${dest.name.uppercase().take(16)}"
            }
        }

        // 2) MODALITÀ DIREZIONE VERSO META (se c'è dest ma senza polyline)
        if (dest != null) {
            val bearingAB = CopilotaCarUtils.initialBearingDeg(gps.lat, gps.lng, dest.lat, dest.lng)
            val distAB = CopilotaCarUtils.haversineKm(gps.lat, gps.lng, dest.lat, dest.lng)
            val corridor = all.mapNotNull { st ->
                if (st.lat == 0.0 || st.lng == 0.0) return@mapNotNull null
                val bSt = CopilotaCarUtils.initialBearingDeg(gps.lat, gps.lng, st.lat, st.lng)
                val ang = CopilotaCarUtils.angleDiffDeg(bSt, bearingAB)
                val rad = Math.toRadians(ang.toDouble())
                val along = st.distKm * cos(rad)
                val lateral = st.distKm * sin(rad)
                if ((along >= -1.0 && along <= distAB + 3.0 && lateral <= 5.0) || st.distKm <= 3.0) {
                    val tag = if (st.distKm <= 3.0) "Vicino" else if (lateral <= 2.0) "Sul tragitto" else "Avanti"
                    st.copy(routeTag = tag, detourKm = lateral)
                } else null
            }
            if (corridor.isNotEmpty()) {
                return corridor to "VERSO ${dest.name.uppercase().take(16)}"
            }
        }

        // 3) MODALITÀ MARCIA (cono anteriore lungo la direzione reale GPS!)
        if (gps.hasValidBearing) {
            val forward = all.mapNotNull { st ->
                if (st.lat == 0.0 || st.lng == 0.0) return@mapNotNull null
                val bSt = CopilotaCarUtils.initialBearingDeg(gps.lat, gps.lng, st.lat, st.lng)
                val ang = CopilotaCarUtils.angleDiffDeg(bSt, gps.bearing)
                val isAhead = ang <= 65f && st.distKm <= 22.0
                val isImmediate = st.distKm <= 3.2
                if (isAhead || isImmediate) {
                    val tag = when {
                        isImmediate -> "Vicino"
                        ang <= 30f -> "Dritto avanti"
                        else -> "Avanti"
                    }
                    st.copy(routeTag = tag)
                } else null
            }
            if (forward.isNotEmpty()) {
                return forward to "AVANTI · ${gps.directionLabel.uppercase()}"
            }
        }

        // 4) MODALITÀ FERMO / SENZA DIREZIONE: raggio comodo vicino (<= 10 km, poi 15 km)
        val near10 = all.filter { it.distKm <= 10.0 }.map { it.copy(routeTag = if (it.distKm <= 3.0) "Vicino" else "In zona") }
        if (near10.size >= 3) {
            return near10 to "COMODI ≤10 KM"
        }
        val near15 = all.filter { it.distKm <= 15.0 }.map { it.copy(routeTag = "In zona") }
        return (if (near15.isNotEmpty()) near15 else all.map { it.copy(routeTag = "In zona") }) to "COMODI ≤15 KM"
    }

    private fun closestPolylineIndex(lat: Double, lng: Double, poly: List<Pair<Double, Double>>): Int {
        var bestIdx = 0
        var bestDist = Double.MAX_VALUE
        for (i in poly.indices) {
            val d = CopilotaCarUtils.haversineKm(lat, lng, poly[i].first, poly[i].second)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun minDistanceToPolylineKm(lat: Double, lng: Double, poly: List<Pair<Double, Double>>): Pair<Double, Int> {
        var bestDist = Double.MAX_VALUE
        var bestIdx = 0
        for (i in poly.indices) {
            val d = CopilotaCarUtils.haversineKm(lat, lng, poly[i].first, poly[i].second)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestDist to bestIdx
    }

    @Suppress("DEPRECATION")
    suspend fun searchPlaces(ctx: Context, query: String, biasLat: Double, biasLng: Double): List<SavedDestination> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.length < 2) return@withContext emptyList()
            val out = mutableListOf<SavedDestination>()

            // 1) Android Geocoder nativo
            try {
                if (Geocoder.isPresent()) {
                    val geo = Geocoder(ctx.applicationContext, Locale.ITALY)
                    val addrs = geo.getFromLocationName(q, 6)
                    if (!addrs.isNullOrEmpty()) {
                        for (a in addrs) {
                            val title = listOfNotNull(
                                a.featureName?.takeIf { !it.matches(Regex("^\\d+$")) },
                                a.thoroughfare,
                                a.locality
                            ).firstOrNull { it.isNotBlank() } ?: q
                            val sub = listOfNotNull(
                                a.locality?.takeIf { !it.equals(title, true) },
                                a.subAdminArea,
                                a.adminArea
                            ).distinct().joinToString(" · ")
                            out.add(SavedDestination(title, sub.ifBlank { "Italia" }, a.latitude, a.longitude))
                        }
                        if (out.isNotEmpty()) return@withContext out
                    }
                }
            } catch (_: Exception) {}

            // 2) Fallback: OpenStreetMap Nominatim
            try {
                val enc = URLEncoder.encode(q, "UTF-8")
                val nomUrl = "https://nominatim.openstreetmap.org/search?format=json&addressdetails=1&countrycodes=it&limit=6&q=$enc"
                val rawNom = httpGet(nomUrl, 9000)
                if (!rawNom.isNullOrBlank()) {
                    val arr = JSONArray(rawNom)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val lat = o.optString("lat").toDoubleOrNull() ?: continue
                        val lng = o.optString("lon").toDoubleOrNull() ?: continue
                        val display = o.optString("display_name", q)
                        val parts = display.split(",").map { it.trim() }.filter { it.isNotBlank() }
                        val title = parts.firstOrNull() ?: q
                        val sub = parts.drop(1).take(2).joinToString(" · ")
                        out.add(SavedDestination(title, sub.ifBlank { "Italia" }, lat, lng))
                    }
                    if (out.isNotEmpty()) return@withContext out
                }
            } catch (_: Exception) {}

            // 3) Fallback finale: Photon
            try {
                val enc = URLEncoder.encode(q, "UTF-8")
                val url = "https://photon.komoot.io/api/?q=$enc&limit=6&lat=$biasLat&lon=$biasLng"
                val raw = httpGet(url, 8000) ?: return@withContext emptyList()
                val root = JSONObject(raw)
                val feats = root.optJSONArray("features") ?: return@withContext emptyList()
                for (i in 0 until feats.length()) {
                    val f = feats.getJSONObject(i)
                    val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                    val lng = coords.optDouble(0, 0.0)
                    val lat = coords.optDouble(1, 0.0)
                    val p = f.optJSONObject("properties") ?: continue
                    val name = p.optString("name", "").ifBlank { p.optString("street", q) }
                    val city = p.optString("city", "").ifBlank { p.optString("county", "") }
                    val state = p.optString("state", "")
                    val sub = listOf(city, state).filter { it.isNotBlank() && !it.equals(name, true) }.joinToString(" · ")
                    out.add(SavedDestination(name, sub.ifBlank { "Italia" }, lat, lng))
                }
            } catch (_: Exception) {}
            out
        }

    /**
     * Calcola Autostrada vs Statale Gratis tramite Valhalla FOSSGIS (supporta nativamente use_highways=0 e use_tolls=0!),
     * decodifica la polyline per il filtro benzinai sul tragitto, e usa OSRM come fallback.
     */
    suspend fun fetchRouteComparison(
        fromLat: Double,
        fromLng: Double,
        dest: SavedDestination,
        fromMaps: Boolean = false
    ): RouteComparison = withContext(Dispatchers.IO) {
        val fastJob = async {
            fetchValhallaRoute(fromLat, fromLng, dest.lat, dest.lng, avoidHighway = false)
                ?: fetchOsrm(fromLat, fromLng, dest.lat, dest.lng)
        }
        val altJob = async {
            fetchValhallaRoute(fromLat, fromLng, dest.lat, dest.lng, avoidHighway = true)
                ?: fetchOsrmAlternative(fromLat, fromLng, dest.lat, dest.lng)
        }
        RouteComparison(
            dest = dest,
            highway = fastJob.await(),
            alternative = altJob.await(),
            updatedAtMs = System.currentTimeMillis(),
            fromMaps = fromMaps
        )
    }

    private fun fetchValhallaRoute(
        fromLat: Double,
        fromLng: Double,
        toLat: Double,
        toLng: Double,
        avoidHighway: Boolean
    ): RouteOption? {
        val useHwy = if (avoidHighway) 0.0 else 1.0
        val useTolls = if (avoidHighway) 0.0 else 1.0
        val body = JSONObject().apply {
            put("locations", JSONArray().apply {
                put(JSONObject().put("lat", fromLat).put("lon", fromLng))
                put(JSONObject().put("lat", toLat).put("lon", toLng))
            })
            put("costing", "auto")
            put("costing_options", JSONObject().apply {
                put("auto", JSONObject().apply {
                    put("use_highways", useHwy)
                    put("use_tolls", useTolls)
                })
            })
            put("units", "kilometers")
        }.toString()

        val raw = httpPostJson(VALHALLA_URL, body, 11000) ?: return null
        return try {
            val trip = JSONObject(raw).optJSONObject("trip") ?: return null
            val summary = trip.optJSONObject("summary") ?: return null
            val mins = (summary.optDouble("time", 0.0) / 60.0).roundToInt().coerceAtLeast(1)
            val km = summary.optDouble("length", 0.0)
            val shape = trip.optJSONArray("legs")?.optJSONObject(0)?.optString("shape", "") ?: ""
            val poly = if (shape.isNotBlank()) downsamplePolyline(decodePolyline(shape, 1e6), 70) else emptyList()
            RouteOption(
                label = if (avoidHighway) "Statale / No Pedaggi" else "Autostrada / Veloce",
                minutes = mins,
                distanceKm = km,
                isHighway = !avoidHighway,
                polyline = poly
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchOsrm(fromLat: Double, fromLng: Double, toLat: Double, toLng: Double): RouteOption? {
        val url = "https://router.project-osrm.org/route/v1/driving/$fromLng,$fromLat;$toLng,$toLat?overview=simplified&geometries=polyline"
        val raw = httpGet(url, 9000) ?: return null
        return try {
            val routes = JSONObject(raw).optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val r = routes.getJSONObject(0)
            val mins = (r.optDouble("duration", 0.0) / 60.0).roundToInt().coerceAtLeast(1)
            val km = r.optDouble("distance", 0.0) / 1000.0
            val geom = r.optString("geometry", "")
            val poly = if (geom.isNotBlank()) downsamplePolyline(decodePolyline(geom, 1e5), 70) else emptyList()
            RouteOption("Autostrada / Veloce", mins, km, isHighway = true, polyline = poly)
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchOsrmAlternative(fromLat: Double, fromLng: Double, toLat: Double, toLng: Double): RouteOption? {
        val url = "https://router.project-osrm.org/route/v1/driving/$fromLng,$fromLat;$toLng,$toLat?overview=simplified&geometries=polyline&alternatives=true"
        val raw = httpGet(url, 9000) ?: return null
        return try {
            val routes = JSONObject(raw).optJSONArray("routes") ?: return null
            if (routes.length() < 2) return null
            val r = routes.getJSONObject(1)
            val mins = (r.optDouble("duration", 0.0) / 60.0).roundToInt().coerceAtLeast(1)
            val km = r.optDouble("distance", 0.0) / 1000.0
            val geom = r.optString("geometry", "")
            val poly = if (geom.isNotBlank()) downsamplePolyline(decodePolyline(geom, 1e5), 70) else emptyList()
            RouteOption("Alternativa", mins, km, isHighway = false, polyline = poly)
        } catch (_: Exception) {
            null
        }
    }

    private fun decodePolyline(encoded: String, precision: Double): List<Pair<Double, Double>> {
        val pts = mutableListOf<Pair<Double, Double>>()
        var index = 0
        var lat = 0
        var lng = 0
        val len = encoded.length
        while (index < len) {
            var b: Int
            var shift = 0
            var result = 0
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < len)
            lat += if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)

            shift = 0
            result = 0
            do {
                if (index >= len) break
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < len)
            lng += if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)

            pts.add((lat / precision) to (lng / precision))
        }
        return pts
    }

    private fun downsamplePolyline(pts: List<Pair<Double, Double>>, maxPts: Int): List<Pair<Double, Double>> {
        if (pts.size <= maxPts) return pts
        val out = ArrayList<Pair<Double, Double>>(maxPts)
        val step = (pts.size - 1).toDouble() / (maxPts - 1).toDouble()
        for (i in 0 until maxPts) {
            val idx = (i * step).roundToInt().coerceIn(0, pts.lastIndex)
            out.add(pts[idx])
        }
        return out
    }

    suspend fun fetchDrivingConditions(lat: Double, lng: Double): DrivingConditions =
        withContext(Dispatchers.IO) {
            val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lng" +
                "&current=temperature_2m,wind_speed_10m,wind_gusts_10m,weather_code,visibility&timezone=auto"
            val raw = httpGet(url, 8000)
            if (raw != null) {
                try {
                    val c = JSONObject(raw).optJSONObject("current")
                    if (c != null) {
                        val temp = c.optDouble("temperature_2m", 12.0)
                        val wind = c.optDouble("wind_speed_10m", 10.0).roundToInt()
                        val gust = c.optDouble("wind_gusts_10m", wind.toDouble()).roundToInt()
                        val visKm = (c.optDouble("visibility", 10000.0) / 1000.0).coerceAtMost(25.0)
                        val desc = wmoToItalian(c.optInt("weather_code", 0))
                        return@withContext DrivingConditions(
                            tempC = temp,
                            windKmh = wind,
                            gustKmh = gust,
                            visibilityKm = visKm,
                            weatherDesc = desc,
                            windAlert = gust >= 50 || wind >= 40,
                            iceRisk = temp <= 3.0,
                            updatedAtMs = System.currentTimeMillis()
                        )
                    }
                } catch (_: Exception) {}
            }
            DrivingConditions(12.0, 12, 18, 10.0, "Variabile", windAlert = false, iceRisk = false)
        }

    // Mappa coordinate reali delle località/zone webcam Liguria & Autostrade di disint.it
    private val CAM_LOCATION_TABLE: List<Pair<String, Pair<Double, Double>>> = listOf(
        "bergeggi" to (44.2470 to 8.4420),
        "zinola" to (44.2830 to 8.4580),
        "savona" to (44.3091 to 8.4772),
        "albisola" to (44.3370 to 8.5080),
        "celle" to (44.3420 to 8.5450),
        "varazze" to (44.3600 to 8.5760),
        "beigua" to (44.4330 to 8.5670),
        "cogoleto" to (44.3890 to 8.6450),
        "argentea" to (44.4420 to 8.6650),
        "arenzano" to (44.4035 to 8.6835),
        "vesima" to (44.4150 to 8.7120),
        "voltri" to (44.4290 to 8.7520),
        "prà" to (44.4265 to 8.7860),
        "pra" to (44.4265 to 8.7860),
        "pegli" to (44.4255 to 8.8160),
        "multedo" to (44.4230 to 8.8310),
        "erzelli" to (44.4270 to 8.8550),
        "sestri ponente" to (44.4215 to 8.8475),
        "sampierdarena" to (44.4110 to 8.8940),
        "matitone" to (44.4105 to 8.9030),
        "sopraelevata" to (44.4070 to 8.9260),
        "porto antico" to (44.4090 to 8.9270),
        "lanterna" to (44.4045 to 8.9045),
        "de ferrari" to (44.4072 to 8.9340),
        "tursi" to (44.4112 to 8.9325),
        "oregina" to (44.4200 to 8.9210),
        "begato" to (44.4460 to 8.9040),
        "rivarolo" to (44.4410 to 8.8930),
        "bolzaneto" to (44.4620 to 8.9010),
        "marassi" to (44.4175 to 8.9550),
        "san fruttuoso" to (44.4110 to 8.9580),
        "apparizione" to (44.4080 to 8.9990),
        "punta vagno" to (44.3940 to 8.9470),
        "corso italia" to (44.3925 to 8.9610),
        "boccadasse" to (44.3895 to 8.9745),
        "vernazzola" to (44.3895 to 8.9830),
        "sturla" to (44.3910 to 8.9890),
        "borgoratti" to (44.4020 to 8.9890),
        "quarto" to (44.3880 to 9.0050),
        "quinto" to (44.3855 to 9.0200),
        "sant'ilario" to (44.3860 to 9.0510),
        "nervi" to (44.3820 to 9.0420),
        "gropallo" to (44.3815 to 9.0450),
        "frugone" to (44.3815 to 9.0480),
        "sori" to (44.3710 to 9.1040),
        "recco" to (44.3615 to 9.1440),
        "rapallo" to (44.3502 to 9.2305),
        "zoagli" to (44.3370 to 9.2680),
        "chiavari" to (44.3165 to 9.3230),
        "lavagna" to (44.3070 to 9.3450),
        "sestri levante" to (44.2730 to 9.3930),
        "deiva" to (44.2190 to 9.5200),
        "brugnato" to (44.2360 to 9.7240),
        "aulla" to (44.2110 to 9.9690),
        "busalla" to (44.5730 to 8.9460),
        "ronco scrivia" to (44.6110 to 8.9530),
        "isola del cantone" to (44.6460 to 8.9560),
        "vignole borbera" to (44.7100 to 8.9040),
        "serravalle" to (44.7228 to 8.8576),
        "tortona" to (44.8960 to 8.8650),
        "milano" to (45.4642 to 9.1900)
    )

    private fun estimateCamLatLng(camName: String, zoneId: String, zoneTitle: String): Pair<Double, Double> {
        val text = "$camName $zoneTitle".lowercase(Locale.ITALY)
        for ((kw, coord) in CAM_LOCATION_TABLE) {
            if (text.contains(kw)) return coord
        }
        return when {
            zoneId.contains("savona", true) -> 44.3091 to 8.4772
            zoneId.contains("ponente", true) -> 44.4180 to 8.7700
            zoneId.contains("sampierdarena", true) -> 44.4110 to 8.8940
            zoneId.contains("sopraelevata", true) -> 44.4070 to 8.9260
            zoneId.contains("centro", true) || zoneId.contains("genova", true) -> 44.4080 to 8.9340
            zoneId.contains("levante", true) -> 44.3870 to 9.0150
            zoneId.contains("cinque-terre", true) -> 44.2250 to 9.6300
            zoneId.contains("milano", true) -> 44.6300 to 8.9400
            else -> 44.4056 to 8.9463
        }
    }

    /**
     * Seleziona le webcam DAVANTI E INTORNO alla posizione GPS reale dell'auto
     * (includendo anche le autostrade MP4 grazie a MediaMetadataRetriever!).
     */
    suspend fun fetchRoadCams(gps: GpsSnapshot, activeDest: SavedDestination? = null): List<CamItem> =
        withContext(Dispatchers.IO) {
            val raw = httpGet("${BASE_WEBCAM}auto-api.php?action=home", 9000) ?: return@withContext emptyList()
            data class ScoredCam(val cam: CamItem, val score: Double, val isBehind: Boolean)
            val scored = mutableListOf<ScoredCam>()

            val targetBearing: Float? = when {
                gps.hasValidBearing -> gps.bearing
                activeDest != null -> CopilotaCarUtils.initialBearingDeg(gps.lat, gps.lng, activeDest.lat, activeDest.lng)
                else -> null
            }

            try {
                val j = JSONObject(raw)
                fun parseArray(key: String, isHighwayGroup: Boolean) {
                    val arr = j.optJSONArray(key) ?: return
                    for (i in 0 until arr.length()) {
                        val g = arr.getJSONObject(i)
                        val zoneId = g.optString("id", "")
                        val title = g.optString("title", "Webcam")
                        val cArr = g.optJSONArray("cams") ?: continue
                        for (k in 0 until cArr.length()) {
                            val c = cArr.getJSONObject(k)
                            val url = c.optString("url", "")
                            val isMp4 = url.contains(".mp4", ignoreCase = true)
                            val videoOnly = c.optBoolean("videoOnly", false)
                            if (url.isBlank() || (videoOnly && !isMp4)) continue

                            val name = c.optString("name", "Webcam")
                            val (cLat, cLng) = estimateCamLatLng(name, zoneId, title)
                            val distKm = CopilotaCarUtils.haversineKm(gps.lat, gps.lng, cLat, cLng)
                            val bearingToCam = CopilotaCarUtils.initialBearingDeg(gps.lat, gps.lng, cLat, cLng)

                            val angDiff = targetBearing?.let { CopilotaCarUtils.angleDiffDeg(bearingToCam, it) }
                            val isBehind = angDiff != null && angDiff > 105f && distKm > 4.0
                            val isAhead = angDiff != null && angDiff <= 65f

                            // Punteggio: vicinanza + davanti a noi + bonus autostrade
                            var score = 100.0 - (distKm * 2.2)
                            if (distKm <= 6.0) score += 25.0
                            if (isAhead) {
                                score += 65.0 - (angDiff!! * 0.4)
                                if (distKm in 2.0..35.0) score += 20.0
                            } else if (angDiff != null && angDiff <= 105f) {
                                score += 15.0
                            } else if (isBehind) {
                                score -= 90.0
                            }
                            if (isHighwayGroup) score += 18.0

                            val aheadTag = when {
                                distKm <= 3.5 -> String.format(Locale.ITALY, "Vicino · %.1f km", distKm)
                                isAhead -> String.format(Locale.ITALY, "Avanti · %.0f km", distKm)
                                else -> String.format(Locale.ITALY, "%.0f km", distKm)
                            }
                            val zoneLabel = if (isHighwayGroup) "Autostrada · $title" else title
                            scored.add(
                                ScoredCam(
                                    CamItem(
                                        name = name,
                                        url = url,
                                        zoneTitle = zoneLabel,
                                        noRef = c.optBoolean("noRef", false),
                                        distKm = distKm,
                                        aheadTag = aheadTag,
                                        isMp4 = isMp4
                                    ),
                                    score = score,
                                    isBehind = isBehind
                                )
                            )
                        }
                    }
                }

                parseArray("autostrade", isHighwayGroup = true)
                parseArray("zones", isHighwayGroup = false)

                val preferred = scored.filterNot { it.isBehind }.sortedByDescending { it.score }
                val finalPool = if (preferred.size >= 4) preferred else scored.sortedByDescending { it.score }

                // Evita di mostrare 5 cam identiche della stessa identica località se ce ne sono altre avanti
                val picked = mutableListOf<CamItem>()
                val usedKeyCount = mutableMapOf<String, Int>()
                for (sc in finalPool) {
                    val baseKey = sc.cam.name.replace(Regex("""\s*\d+$"""), "").trim().lowercase()
                    val cnt = usedKeyCount[baseKey] ?: 0
                    if (cnt >= 2 && picked.size < 6) continue
                    picked.add(sc.cam)
                    usedKeyCount[baseKey] = cnt + 1
                    if (picked.size >= 8) break
                }
                return@withContext picked
            } catch (_: Exception) {}
            emptyList()
        }

    suspend fun downloadBitmap(rawUrl: String, targetW: Int, targetH: Int, noRef: Boolean = false): Bitmap? =
        withContext(Dispatchers.IO) {
            if (rawUrl.isBlank()) return@withContext null

            if (rawUrl.contains(".mp4", ignoreCase = true)) {
                val retriever = MediaMetadataRetriever()
                return@withContext try {
                    val headers = HashMap<String, String>()
                    headers["User-Agent"] = "Mozilla/5.0 (Android Auto) DisintCopilota/1.3"
                    if (!noRef) headers["Referer"] = "https://www.disint.it/webcam/"
                    retriever.setDataSource(rawUrl, headers)
                    val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.frameAtTime
                        ?: return@withContext null
                    val scaled = Bitmap.createScaledBitmap(frame, targetW, targetH, true)
                    if (scaled != frame) frame.recycle()
                    scaled
                } catch (_: Exception) {
                    null
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
            }

            val sep = if (rawUrl.contains("?")) "&" else "?"
            val finalUrl = "${rawUrl}${sep}r=${Random.nextInt(100000, 999999)}"
            val conn = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0 DisintCopilota/1.3")
                if (!noRef) setRequestProperty("Referer", "https://www.disint.it/webcam/")
            }
            try {
                if (conn.responseCode !in 200..299) return@withContext null
                val bytes = conn.inputStream.use { it.readBytes() }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
                val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
                if (scaled != bmp) bmp.recycle()
                scaled
            } catch (_: Exception) {
                null
            } finally {
                conn.disconnect()
            }
        }

    private fun wmoToItalian(code: Int): String = when (code) {
        0 -> "Sereno"
        1, 2 -> "Poco nuvoloso"
        3 -> "Nuvoloso"
        45, 48 -> "Nebbia"
        51, 53, 55, 56, 57 -> "Pioviggine"
        61, 63, 65, 66, 67 -> "Pioggia"
        71, 73, 75, 77, 85, 86 -> "Neve"
        80, 81, 82 -> "Rovesci"
        95, 96, 99 -> "Temporale"
        else -> "Variabile"
    }
}
