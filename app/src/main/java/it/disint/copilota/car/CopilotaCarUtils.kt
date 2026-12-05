package it.disint.copilota.car

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.CarIcon
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.*

data class GpsSnapshot(
    val lat: Double,
    val lng: Double,
    val bearing: Float,
    val hasValidBearing: Boolean,
    val speedKmh: Int,
    val accuracyM: Float,
    val fixTimeMs: Long,
    val isFallback: Boolean
) {
    val updatedHHmm: String
        get() = if (isFallback || fixTimeMs <= 0L) "—"
        else SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(fixTimeMs))

    val directionLabel: String
        get() = when {
            isFallback -> "Genova (no GPS)"
            !hasValidBearing -> if (speedKmh < 8) "Fermo · GPS" else "GPS live"
            bearing in 235f..305f -> "Dir. Ponente"
            bearing in 55f..125f -> "Dir. Levante"
            bearing in 125f..235f -> "Dir. Sud"
            else -> "Dir. Nord / Appennino"
        }
}

object CopilotaCarUtils {
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private data class TrackPoint(val lat: Double, val lng: Double, val timeMs: Long)

    private val lock = Any()
    private val trail = ArrayDeque<TrackPoint>()
    @Volatile
    private var latestFix: Location? = null
    @Volatile
    private var smoothedBearing: Float? = null
    @Volatile
    private var lastBearingTimeMs: Long = 0L
    private var activeLm: LocationManager? = null
    private var activeListener: LocationListener? = null
    private var activeClients: Int = 0

    @SuppressLint("MissingPermission")
    fun startLiveGps(ctx: Context) {
        val hasFine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return

        synchronized(lock) {
            activeClients++
            if (activeListener != null) return
            val lm = ctx.applicationContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    ingestLocation(location)
                }
                @Deprecated("Deprecated in Android API")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            activeLm = lm
            activeListener = listener

            // Ingest last known subito per avere un punto iniziale sensato
            pickBestLastKnown(lm)?.let { ingestLocation(it) }

            try {
                if (hasFine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 5f, listener, Looper.getMainLooper())
                }
            } catch (_: Exception) {}
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, 2500L, 8f, listener, Looper.getMainLooper())
                } else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 6000L, 25f, listener, Looper.getMainLooper())
                }
            } catch (_: Exception) {}

            // Richiedi anche un fix immediato su Android 11+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    val prefProv = when {
                        hasFine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.allProviders.contains(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
                        else -> LocationManager.NETWORK_PROVIDER
                    }
                    lm.getCurrentLocation(prefProv, null, ctx.applicationContext.mainExecutor) { loc ->
                        if (loc != null) ingestLocation(loc)
                    }
                } catch (_: Exception) {}
            }
        }
    }

    fun stopLiveGps() {
        synchronized(lock) {
            activeClients = (activeClients - 1).coerceAtLeast(0)
            if (activeClients > 0) return
            try {
                activeListener?.let { activeLm?.removeUpdates(it) }
            } catch (_: Exception) {}
            activeListener = null
            activeLm = null
        }
    }

    private fun ingestLocation(loc: Location) {
        synchronized(lock) {
            val prev = latestFix
            val isNewGps = loc.provider == LocationManager.GPS_PROVIDER
            val isPrevGps = prev?.provider == LocationManager.GPS_PROVIDER
            val nowMs = System.currentTimeMillis()
            val prevAgeMs = if (prev != null) (nowMs - prev.time).coerceAtLeast(0L) else Long.MAX_VALUE

            // Non lasciare MAI che il provider NETWORK/PASSIVE sovrascriva un GPS fresco (< 20s)
            if (prev != null && isPrevGps && !isNewGps && prevAgeMs < 20_000L) {
                return
            }
            // Ignora fix palesemente più vecchi del precedente
            if (prev != null && loc.time + 3000L < prev.time && isNewGps == isPrevGps) {
                return
            }

            latestFix = loc

            // Aggiorna la scia solo con fix abbastanza precisi
            if (!loc.hasAccuracy() || loc.accuracy <= 65f) {
                val lastPt = trail.lastOrNull()
                if (lastPt == null || haversineMeters(lastPt.lat, lastPt.lng, loc.latitude, loc.longitude) >= 15.0) {
                    trail.addLast(TrackPoint(loc.latitude, loc.longitude, loc.time))
                    while (trail.size > 30) trail.removeFirst()
                }

                // Calcola vettore direzione reale sugli ultimi 120..700m di spostamento
                val anchor = trail.lastOrNull { pt ->
                    val d = haversineMeters(pt.lat, pt.lng, loc.latitude, loc.longitude)
                    val dt = (loc.time - pt.timeMs).coerceAtLeast(0L)
                    d in 120.0..1500.0 && dt <= 180_000L
                }
                if (anchor != null) {
                    smoothedBearing = initialBearingDeg(anchor.lat, anchor.lng, loc.latitude, loc.longitude)
                    lastBearingTimeMs = nowMs
                } else if (isNewGps && loc.hasBearing() && loc.speed >= 4.0f) {
                    // Fallback GPS bearing istantaneo solo se realmente in movimento (>= 14 km/h)
                    smoothedBearing = normalizeDeg(loc.bearing)
                    lastBearingTimeMs = nowMs
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun pickBestLastKnown(lm: LocationManager): Location? {
        val candidates = mutableListOf<Location>()
        val providers = buildList {
            add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        for (p in providers) {
            val l = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null }
            if (l != null) candidates.add(l)
        }
        if (candidates.isEmpty()) return null
        val now = System.currentTimeMillis()
        // Preferisci GPS recente (<= 60s) rispetto a NETWORK
        val freshGps = candidates.filter { it.provider == LocationManager.GPS_PROVIDER && (now - it.time) <= 60_000L }
            .maxByOrNull { it.time }
        if (freshGps != null) return freshGps
        return candidates.maxByOrNull { it.time }
    }

    fun readGps(ctx: Context): GpsSnapshot {
        val hasFine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            try {
                // Assicura che il tracking live sia attivo
                if (activeListener == null) startLiveGps(ctx)
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val lastKnown = pickBestLastKnown(lm)
                if (lastKnown != null) ingestLocation(lastKnown)

                val best = latestFix ?: lastKnown
                if (best != null) {
                    val now = System.currentTimeMillis()
                    val speedKmh = (best.speed * 3.6f).roundToInt().coerceAtLeast(0)
                    val vecBearing = smoothedBearing?.takeIf { (now - lastBearingTimeMs) <= 5 * 60_000L }
                    val validBearing: Float? = when {
                        vecBearing != null -> vecBearing
                        best.provider == LocationManager.GPS_PROVIDER && best.hasBearing() && best.speed >= 3.5f ->
                            normalizeDeg(best.bearing)
                        else -> null
                    }
                    return GpsSnapshot(
                        lat = best.latitude,
                        lng = best.longitude,
                        bearing = validBearing ?: 0f,
                        hasValidBearing = validBearing != null,
                        speedKmh = speedKmh,
                        accuracyM = if (best.hasAccuracy()) best.accuracy else 50f,
                        fixTimeMs = best.time,
                        isFallback = false
                    )
                }
            } catch (_: Exception) {}
        }
        // Fallback Genova Centro se GPS non concesso o mai fixato
        return GpsSnapshot(44.4056, 8.9463, 0f, hasValidBearing = false, speedKmh = 0, accuracyM = 999f, fixTimeMs = 0L, isFallback = true)
    }

    fun haversineKm(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double =
        haversineMeters(lat1, lng1, lat2, lng2) / 1000.0

    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
        return 2 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    fun initialBearingDeg(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lng2 - lng1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        return normalizeDeg(Math.toDegrees(atan2(y, x)).toFloat())
    }

    fun normalizeDeg(deg: Float): Float = ((deg % 360f) + 360f) % 360f

    fun angleDiffDeg(a: Float, b: Float): Float {
        val diff = abs(normalizeDeg(a) - normalizeDeg(b))
        return if (diff > 180f) 360f - diff else diff
    }

    fun formatTime(ms: Long): String =
        if (ms <= 0L) "—" else SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(ms))

    fun navigateTo(carContext: CarContext, lat: Double, lng: Double, label: String, avoidTolls: Boolean = false) {
        val uri = if (avoidTolls) {
            Uri.parse("google.navigation:q=$lat,$lng&avoid=t")
        } else {
            Uri.parse("geo:$lat,$lng?q=$lat,$lng(${Uri.encode(label)})")
        }
        try {
            val intent = Intent(CarContext.ACTION_NAVIGATE, uri)
            carContext.startCarApp(intent)
        } catch (_: Exception) {
            CarToast.makeText(carContext, "Avvio navigatore non disponibile", CarToast.LENGTH_SHORT).show()
        }
    }

    fun speak(ctx: Context, text: String) {
        if (tts == null) {
            tts = TextToSpeech(ctx.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.ITALIAN
                    ttsReady = true
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "copilota_tts")
                }
            }
        } else if (ttsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "copilota_tts")
        }
    }

    fun stopSpeaking() {
        try { tts?.stop() } catch (_: Exception) {}
    }

    fun badgeIcon(symbol: String, colorHex: String): CarIcon {
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val col = Color.parseColor(colorHex)

        c.drawCircle(size / 2f, size / 2f, size * 0.44f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
        })
        c.drawCircle(size / 2f, size / 2f, size * 0.44f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = col
            style = Paint.Style.STROKE
            strokeWidth = 6f
        })

        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = col
            textSize = 50f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val fm = p.fontMetrics
        val y = size / 2f - (fm.ascent + fm.descent) / 2f
        c.drawText(symbol, size / 2f, y, p)
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    /** Icona compatta per ActionStrip (solo-icona) per cambiare ordine Economici (€) <-> Vicini (km). */
    fun actionSortBadge(label: String): CarIcon {
        val sz = 64
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRoundRect(RectF(6f, 10f, 58f, 54f), 14f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
        })
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = if (label.length <= 1) 30f else 22f
            typeface = Typeface.DEFAULT_BOLD
        }
        val fm = p.fontMetrics
        val y = sz / 2f - (fm.ascent + fm.descent) / 2f
        c.drawText(label, sz / 2f, y, p)
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }
}
