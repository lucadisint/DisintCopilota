package it.disint.copilota.car

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.speech.tts.TextToSpeech
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.CarIcon
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import java.util.Locale

data class GpsSnapshot(
    val lat: Double,
    val lng: Double,
    val bearing: Float,
    val speedKmh: Int,
    val isFallback: Boolean
) {
    val directionLabel: String
        get() = when {
            isFallback -> "Genova (GPS)"
            bearing in 45f..135f -> "Dir. Levante"
            bearing in 135f..225f -> "Dir. Sud"
            bearing in 225f..315f -> "Dir. Ponente"
            else -> "Dir. Nord / Appennino"
        }
}

object CopilotaCarUtils {
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    fun readGps(ctx: Context): GpsSnapshot {
        val hasFine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (hasFine || hasCoarse) {
            try {
                val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                var best: Location? = null
                for (p in providers) {
                    val loc = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null }
                    if (loc != null && (best == null || loc.time > best.time)) best = loc
                }
                if (best != null) {
                    return GpsSnapshot(
                        lat = best.latitude,
                        lng = best.longitude,
                        bearing = best.bearing,
                        speedKmh = (best.speed * 3.6f).toInt(),
                        isFallback = false
                    )
                }
            } catch (_: Exception) {}
        }
        // Fallback Genova Centro se GPS non ancora fixato
        return GpsSnapshot(44.4056, 8.9463, 270f, 0, isFallback = true)
    }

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

        // Cerchio scuro con anello luminoso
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
}
