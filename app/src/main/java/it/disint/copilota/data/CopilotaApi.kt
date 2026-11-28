package it.disint.copilota.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.location.Geocoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt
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
    val prices: Map<String, FuelPrice>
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
    val allZoneSorted: List<FuelStation>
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
    val isHighway: Boolean
)

data class RouteComparison(
    val dest: SavedDestination,
    val highway: RouteOption?,
    val alternative: RouteOption?
) {
    val recommendAlternative: Boolean
        get() {
            val h = highway ?: return alternative != null
            val a = alternative ?: return false
            // Consiglia statale se è più veloce o costa al massimo +5 min risparmiando il pedaggio
            return a.minutes <= h.minutes + 5
        }
}

data class DrivingConditions(
    val tempC: Double,
    val windKmh: Int,
    val gustKmh: Int,
    val visibilityKm: Double,
    val weatherDesc: String,
    val windAlert: Boolean,
    val iceRisk: Boolean
)

data class CamItem(
    val name: String,
    val url: String,
    val zoneTitle: String,
    val noRef: Boolean = false
)

object CopilotaApi {
    private const val BASE_CARB = "https://www.disint.it/carburanti/"
    private const val BASE_WEBCAM = "https://www.disint.it/webcam/"

    private val HWY_REGEX = Regex(
        """\b(autostrad\w*|area\s+di\s+servizio|a\.d\.s\.|ads\b|a[1-9]\d?\b|diramazione|tangenziale)\b""",
        RegexOption.IGNORE_CASE
    )

    private fun httpGet(urlStr: String, timeoutMs: Int = 9000): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            setRequestProperty("User-Agent", "DisintCopilota/1.0 (AndroidAuto)")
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

    private fun detectHighway(name: String, address: String): Boolean {
        val full = "$name $address"
        return HWY_REGEX.containsMatchIn(full) ||
            full.contains("km ", ignoreCase = true) && full.contains("dir.", ignoreCase = true)
    }

    suspend fun fetchFuel30Comparison(
        lat: Double,
        lng: Double,
        fuel: String,
        radiusKm: Int = 30
    ): Fuel30Comparison = withContext(Dispatchers.IO) {
        val raw = httpGet("${BASE_CARB}api.php?action=search&lat=$lat&lng=$lng&radius=$radiusKm", 11000)
            ?: return@withContext Fuel30Comparison(fuel, radiusKm, 0, 0, null, null, emptyList())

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
                    stations.add(
                        FuelStation(
                            brand = s.optString("b", "Indipendente"),
                            name = name,
                            address = addr,
                            city = s.optString("c", ""),
                            distKm = s.optDouble("dist", 0.0),
                            lat = s.optDouble("la", 0.0),
                            lng = s.optDouble("ln", 0.0),
                            updated = s.optString("d", ""),
                            isHighway = detectHighway(name, addr),
                            prices = pMap
                        )
                    )
                }
            }
        } catch (_: Exception) {}

        val withFuel = stations.filter { it.priceFor(fuel) != null }
        val hwy = withFuel.filter { it.isHighway }.sortedBy { it.priceFor(fuel) }
        val zone = withFuel.filterNot { it.isHighway }.sortedBy { it.priceFor(fuel) }

        Fuel30Comparison(
            fuel = fuel,
            radiusKm = radiusKm,
            totalZoneCount = zone.size,
            totalHighwayCount = hwy.size,
            bestZone = zone.firstOrNull(),
            bestHighway = hwy.firstOrNull(),
            allZoneSorted = zone.take(10)
        )
    }

    @Suppress("DEPRECATION")
    suspend fun searchPlaces(ctx: Context, query: String, biasLat: Double, biasLng: Double): List<SavedDestination> =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            if (q.length < 2) return@withContext emptyList()
            val out = mutableListOf<SavedDestination>()

            // 1) Android Geocoder nativo (Google Play Services: veloce e conosce ogni città/via in Italia)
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

    suspend fun fetchRouteComparison(
        fromLat: Double,
        fromLng: Double,
        dest: SavedDestination
    ): RouteComparison = withContext(Dispatchers.IO) {
        val fastJob = async {
            fetchOsrm(fromLat, fromLng, dest.lat, dest.lng, excludeMotorway = false)
        }
        val altJob = async {
            fetchOsrm(fromLat, fromLng, dest.lat, dest.lng, excludeMotorway = true)
        }
        RouteComparison(dest, fastJob.await(), altJob.await())
    }

    private fun fetchOsrm(
        fromLat: Double,
        fromLng: Double,
        toLat: Double,
        toLng: Double,
        excludeMotorway: Boolean
    ): RouteOption? {
        val excl = if (excludeMotorway) "&exclude=motorway" else ""
        val url = "https://router.project-osrm.org/route/v1/driving/$fromLng,$fromLat;$toLng,$toLat?overview=false$excl"
        val raw = httpGet(url, 9000) ?: return null
        return try {
            val j = JSONObject(raw)
            val routes = j.optJSONArray("routes") ?: return null
            if (routes.length() == 0) return null
            val r = routes.getJSONObject(0)
            val mins = (r.optDouble("duration", 0.0) / 60.0).roundToInt().coerceAtLeast(1)
            val km = r.optDouble("distance", 0.0) / 1000.0
            RouteOption(
                label = if (excludeMotorway) "Statale / No Pedaggi" else "Autostrada / Veloce",
                minutes = mins,
                distanceKm = km,
                isHighway = !excludeMotorway
            )
        } catch (_: Exception) {
            null
        }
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
                            iceRisk = temp <= 3.0
                        )
                    }
                } catch (_: Exception) {}
            }
            DrivingConditions(12.0, 12, 18, 10.0, "Variabile", windAlert = false, iceRisk = false)
        }

    suspend fun fetchRoadCams(bearingDeg: Float): List<CamItem> = withContext(Dispatchers.IO) {
        val raw = httpGet("${BASE_WEBCAM}auto-api.php?action=home", 9000) ?: return@withContext emptyList()
        val out = mutableListOf<CamItem>()
        try {
            val j = JSONObject(raw)
            // Prioritizza le webcam autostradali e poi le zone coerenti con la direzione di marcia
            val priorityGroups = mutableListOf<Pair<String, String>>()
            val isWest = bearingDeg in 200f..340f
            val isEast = bearingDeg in 20f..160f

            fun parseArray(key: String) {
                val arr = j.optJSONArray(key) ?: return
                for (i in 0 until arr.length()) {
                    val g = arr.getJSONObject(i)
                    val title = g.optString("title", "Webcam")
                    val cArr = g.optJSONArray("cams") ?: continue
                    for (k in 0 until cArr.length()) {
                        val c = cArr.getJSONObject(k)
                        val url = c.optString("url", "")
                        val videoOnly = c.optBoolean("videoOnly", false)
                        if (url.isNotBlank() && !videoOnly && !url.contains(".mp4", true)) {
                            out.add(CamItem(c.optString("name", "Webcam"), url, title, c.optBoolean("noRef", false)))
                        }
                    }
                }
            }

            parseArray("autostrade")
            parseArray("zones")

            // Riordina leggermente per direzione GPS (Ponente vs Levante)
            val ordered = out.sortedByDescending { cam ->
                val t = "${cam.zoneTitle} ${cam.name}".lowercase()
                when {
                    isWest && (t.contains("ponente") || t.contains("a10") || t.contains("voltri") || t.contains("pegli") || t.contains("arenzano")) -> 3
                    isEast && (t.contains("levante") || t.contains("a12") || t.contains("nervi") || t.contains("recco")) -> 3
                    t.contains("sopraelevata") || t.contains("a10") || t.contains("a7") -> 2
                    else -> 1
                }
            }
            return@withContext ordered.take(8)
        } catch (_: Exception) {}
        out.take(8)
    }

    suspend fun downloadBitmap(rawUrl: String, targetW: Int, targetH: Int, noRef: Boolean = false): Bitmap? =
        withContext(Dispatchers.IO) {
            if (rawUrl.isBlank()) return@withContext null
            val sep = if (rawUrl.contains("?")) "&" else "?"
            val finalUrl = "${rawUrl}${sep}r=${Random.nextInt(100000, 999999)}"
            val conn = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0 DisintCopilota/1.0")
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
