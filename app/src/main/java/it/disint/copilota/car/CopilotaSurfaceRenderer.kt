package it.disint.copilota.car

import android.graphics.*
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import it.disint.copilota.data.DrivingConditions
import it.disint.copilota.data.Fuel30Comparison
import it.disint.copilota.data.RouteComparison
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SurfaceMode { FUEL30, ROUTE_AB, RADAR, BRIEFING, WEBCAM_PREVIEW }

object CopilotaSurfaceRenderer : SurfaceCallback {
    private var surfaceContainer: SurfaceContainer? = null
    private var visibleArea: Rect? = null

    var mode: SurfaceMode = SurfaceMode.FUEL30
    var fuelData: Fuel30Comparison? = null
    var routeData: RouteComparison? = null
    var radarData: DrivingConditions? = null
    var directionLabel: String = "GPS LIVE"
    var speedKmh: Int = 0
    var briefingLines: List<String> = emptyList()
    var briefingActive: Boolean = false
    var previewBitmap: Bitmap? = null
    var previewTitle: String = ""

    fun attach(carContext: CarContext) {
        try {
            carContext.getCarService(AppManager::class.java).setSurfaceCallback(this)
        } catch (_: Exception) {}
    }

    fun clear() {
        surfaceContainer = null
        visibleArea = null
        previewBitmap?.recycle()
        previewBitmap = null
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        this.surfaceContainer = surfaceContainer
        render()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        this.visibleArea = visibleArea
        render()
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        this.surfaceContainer = null
    }

    fun render() {
        val sc = surfaceContainer ?: return
        val surface = sc.surface ?: return
        if (!surface.isValid) return

        val canvas = try {
            surface.lockCanvas(null)
        } catch (_: Exception) {
            return
        } ?: return

        try {
            val w = canvas.width.toFloat()
            val h = canvas.height.toFloat()

            // Sfondo dark cockpit con griglia leggera
            val bgPaint = Paint().apply {
                shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#0A101D"), Color.parseColor("#111A2E"), Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            val gridPaint = Paint().apply {
                color = Color.argb(18, 148, 163, 184)
                strokeWidth = 1f
            }
            var gx = 0f
            while (gx < w) { canvas.drawLine(gx, 0f, gx, h, gridPaint); gx += 42f }
            var gy = 0f
            while (gy < h) { canvas.drawLine(0f, gy, w, gy, gridPaint); gy += 42f }

            // Area sicura a destra del pannello sinistro di MapWithContentTemplate
            val va = visibleArea
            val left = if (va != null && va.left > w * 0.25f) va.left.toFloat() + 14f else w * 0.42f
            val right = (va?.right?.toFloat() ?: w) - 18f
            val top = (va?.top?.toFloat() ?: 0f) + 14f
            val bottom = (va?.bottom?.toFloat() ?: h) - 18f
            if (right - left < 160f || bottom - top < 120f) return

            when (mode) {
                SurfaceMode.FUEL30 -> drawFuel30(canvas, left, top, right, bottom)
                SurfaceMode.ROUTE_AB -> drawRouteAB(canvas, left, top, right, bottom)
                SurfaceMode.RADAR -> drawRadar(canvas, left, top, right, bottom)
                SurfaceMode.BRIEFING -> drawBriefing(canvas, left, top, right, bottom)
                SurfaceMode.WEBCAM_PREVIEW -> drawWebcamPreview(canvas, left, top, right, bottom)
            }
        } finally {
            try {
                surface.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {}
        }
    }

    private fun drawTopHud(c: Canvas, l: Float, t: Float, r: Float, tag: String, tagColor: Int, mid: String) {
        val barH = 44f
        val rect = RectF(l, t, r, t + barH)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(225, 15, 23, 42) }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(45, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
        }
        c.drawRoundRect(rect, 22f, 22f, fill)
        c.drawRoundRect(rect, 22f, 22f, stroke)

        val pTag = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tagColor
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
        }
        c.drawText(tag, l + 18f, t + 28f, pTag)

        val pMid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0")
            textSize = 17f
        }
        c.drawText(mid, l + (r - l) * 0.42f, t + 28f, pMid)

        val timeStr = SimpleDateFormat("HH:mm", Locale.ITALY).format(Date())
        val pTime = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FBBF24")
            textSize = 19f
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.RIGHT
        }
        c.drawText(timeStr, r - 18f, t + 28f, pTime)
    }

    private fun drawFuel30(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val data = fuelData
        drawTopHud(c, l, t, r, "BENZINA 30 KM", Color.parseColor("#34D399"), data?.fuel ?: "Caricamento…")

        val bodyT = t + 58f
        val w = r - l
        val bannerH = 92f
        val bannerRect = RectF(l, bodyT, r, bodyT + bannerH)
        c.drawRoundRect(bannerRect, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 6, 78, 59)
        })
        c.drawRoundRect(bannerRect, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34D399")
            style = Paint.Style.STROKE
            strokeWidth = 2f
        })

        val pSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#A7F3D0"); textSize = 16f; typeface = Typeface.DEFAULT_BOLD }
        val pBig = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 34f; typeface = Typeface.DEFAULT_BOLD }
        val pSub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#D1FAE5"); textSize = 18f }

        if (data == null || data.bestZone == null) {
            c.drawText("SCANSIONE DISTRIBUTORI NEL RAGGIO 30 KM…", l + 20f, bodyT + 38f, pSmall)
            c.drawText("Ricerca GPS in corso", l + 20f, bodyT + 74f, pSub)
            return
        }

        val diff = data.diffPerLiter
        val save = data.savings50L
        c.drawText("CONFRONTO RAGGIO ${data.radiusKm} KM (${data.totalZoneCount} ZONA · ${data.totalHighwayCount} AUTOSTRADA)", l + 18f, bodyT + 28f, pSmall)
        if (diff != null && diff > 0.01) {
            c.drawText(String.format(Locale.ITALY, "-%.2f €/L", diff), l + 18f, bodyT + 72f, pBig)
            c.drawText("≈ ${save ?: 0} € risparmiati su un pieno (50 L)", l + 185f, bodyT + 68f, pSub)
        } else {
            val zPrice = data.bestZone.priceFor(data.fuel) ?: 0.0
            c.drawText(String.format(Locale.ITALY, "%.3f €/L", zPrice), l + 18f, bodyT + 72f, pBig)
            c.drawText("Miglior prezzo in zona entro 30 km", l + 205f, bodyT + 68f, pSub)
        }

        // Due card affiancate: Zona vs Autostrada
        val cardT = bodyT + bannerH + 14f
        val cardH = (b - cardT).coerceAtLeast(110f)
        val gap = 14f
        val halfW = (w - gap) / 2f

        drawFuelCard(
            c, RectF(l, cardT, l + halfW, cardT + cardH),
            "MIGLIORE IN ZONA",
            "${data.bestZone.brand} · ${data.bestZone.city}",
            String.format(Locale.ITALY, "%.1f km dal GPS", data.bestZone.distKm),
            data.bestZone.priceFor(data.fuel)?.let { String.format(Locale.ITALY, "%.3f €", it) } ?: "N/D",
            Color.parseColor("#34D399"),
            Color.argb(50, 16, 185, 129)
        )

        val hwy = data.bestHighway
        drawFuelCard(
            c, RectF(l + halfW + gap, cardT, r, cardT + cardH),
            "IN AUTOSTRADA (≤30 KM)",
            hwy?.let { "${it.brand} · ${it.name}" } ?: "Nessuna area nel raggio",
            hwy?.let { String.format(Locale.ITALY, "%.1f km dal GPS", it.distKm) } ?: "Solo rete urbana/statale",
            hwy?.priceFor(data.fuel)?.let { String.format(Locale.ITALY, "%.3f €", it) } ?: "—",
            Color.parseColor("#F87171"),
            Color.argb(190, 30, 41, 59)
        )
    }

    private fun drawFuelCard(
        c: Canvas,
        rect: RectF,
        header: String,
        title: String,
        sub: String,
        price: String,
        accent: Int,
        bgColor: Int
    ) {
        c.drawRoundRect(rect, 14f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor })
        c.drawRoundRect(rect, 14f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
        })
        val pH = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; textSize = 15f; typeface = Typeface.DEFAULT_BOLD }
        val pT = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 19f; typeface = Typeface.DEFAULT_BOLD }
        val pS = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#CBD5E1"); textSize = 15f }
        val pP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; textSize = 36f; typeface = Typeface.MONOSPACE }

        c.drawText(header, rect.left + 14f, rect.top + 26f, pH)
        c.drawText(title.take(24), rect.left + 14f, rect.top + 54f, pT)
        c.drawText(sub.take(28), rect.left + 14f, rect.top + 78f, pS)
        c.drawText(price, rect.left + 14f, rect.bottom - 22f, pP)
    }

    private fun drawRouteAB(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val rc = routeData
        drawTopHud(c, l, t, r, "PERCORSO A → B", Color.parseColor("#FBBF24"), rc?.dest?.name ?: "Scegli Punto B")

        val bodyT = t + 58f
        val box = RectF(l, bodyT, r, bodyT + 150f)
        c.drawRoundRect(box, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0C1526") })
        c.drawRoundRect(box, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(40, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 1.5f
        })

        val pLbl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 19f; typeface = Typeface.DEFAULT_BOLD }
        if (rc == null) {
            c.drawText("Punto A: GPS rilevato automaticamente", l + 20f, bodyT + 55f, pLbl)
            c.drawText("Tocca 'Scegli Punto B' a sinistra per confrontare", l + 20f, bodyT + 92f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#94A3B8"); textSize = 17f
            })
            return
        }

        c.drawText("A: Posizione GPS  ━━▶  B: ${rc.dest.name}", l + 18f, bodyT + 34f, pLbl)

        // Due archi stilizzati (Autostrada sopra, Statale sotto)
        val pathTop = Path().apply {
            moveTo(l + 28f, bodyT + 95f)
            quadTo((l + r) / 2f, bodyT + 46f, r - 28f, bodyT + 90f)
        }
        c.drawPath(pathTop, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (rc.recommendAlternative) Color.parseColor("#F59E0B") else Color.parseColor("#22C55E")
            style = Paint.Style.STROKE
            strokeWidth = 8f
            strokeCap = Paint.Cap.ROUND
        })

        val pathBot = Path().apply {
            moveTo(l + 28f, bodyT + 108f)
            quadTo((l + r) / 2f, bodyT + 148f, r - 28f, bodyT + 104f)
        }
        c.drawPath(pathBot, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
        })

        val cardT = bodyT + 164f
        val cardH = (b - cardT).coerceAtLeast(88f)
        val halfW = (r - l - 14f) / 2f
        val hwy = rc.highway
        val alt = rc.alternative

        drawFuelCard(
            c, RectF(l, cardT, l + halfW, cardT + cardH),
            "AUTOSTRADA / VELOCE",
            hwy?.let { String.format(Locale.ITALY, "%.0f km · Con pedaggi", it.distanceKm) } ?: "N/D",
            if (!rc.recommendAlternative) "Consigliata" else "Alternativa",
            hwy?.let { "${it.minutes} min" } ?: "—",
            if (!rc.recommendAlternative) Color.parseColor("#34D399") else Color.parseColor("#FBBF24"),
            Color.argb(190, 30, 41, 59)
        )

        drawFuelCard(
            c, RectF(l + halfW + 14f, cardT, r, cardT + cardH),
            "STATALE / NO PEDAGGI",
            alt?.let { String.format(Locale.ITALY, "%.0f km · Gratis", it.distanceKm) } ?: "N/D",
            if (rc.recommendAlternative) "Consigliata (Gratis)" else "Senza autostrada",
            alt?.let { "${it.minutes} min" } ?: "—",
            Color.parseColor("#34D399"),
            Color.argb(45, 16, 185, 129)
        )
    }

    private fun drawRadar(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val d = radarData
        drawTopHud(c, l, t, r, "RADAR GUIDA", Color.parseColor("#C084FC"), "$directionLabel · $speedKmh km/h")

        val bodyT = t + 58f
        val w = r - l
        val gap = 12f
        val cw = (w - gap * 2f) / 3f
        val ch = 125f

        val windColor = if (d?.windAlert == true) Color.parseColor("#EF4444") else Color.parseColor("#34D399")
        val iceColor = if (d?.iceRisk == true) Color.parseColor("#38BDF8") else Color.parseColor("#60A5FA")

        drawMiniMetric(c, RectF(l, bodyT, l + cw, bodyT + ch), "VENTO / RAFFICHE",
            d?.let { "${it.gustKmh} km/h" } ?: "—",
            if (d?.windAlert == true) "Attenzione viadotti" else "Vento ${d?.windKmh ?: 0} km/h", windColor)

        drawMiniMetric(c, RectF(l + cw + gap, bodyT, l + cw * 2 + gap, bodyT + ch), "TEMP / GHIACCIO",
            d?.let { String.format(Locale.ITALY, "%.0f°C", it.tempC) } ?: "—",
            if (d?.iceRisk == true) "Rischio ghiaccio!" else "Asfalto regolare", iceColor)

        drawMiniMetric(c, RectF(l + (cw + gap) * 2, bodyT, r, bodyT + ch), "VISIBILITÀ",
            d?.let { String.format(Locale.ITALY, "%.0f km", it.visibilityKm) } ?: "—",
            d?.weatherDesc ?: "Caricamento…", Color.parseColor("#A78BFA"))

        val stripT = bodyT + ch + 16f
        val strip = RectF(l, stripT, r, b)
        c.drawRoundRect(strip, 14f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 15, 23, 42) })
        c.drawRoundRect(strip, 14f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 167, 139, 250); style = Paint.Style.STROKE; strokeWidth = 1.5f
        })
        c.drawText("WEBCAM LUNGO LA TUA DIREZIONE ($directionLabel)", l + 18f, stripT + 32f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 17f; typeface = Typeface.DEFAULT_BOLD
        })
        c.drawText("Seleziona una webcam dal pannello a sinistra per lo snapshot live", l + 18f, stripT + 66f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1"); textSize = 16f
        })
    }

    private fun drawMiniMetric(c: Canvas, rect: RectF, title: String, value: String, sub: String, color: Int) {
        c.drawRoundRect(rect, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 30, 41, 59) })
        c.drawRoundRect(rect, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; style = Paint.Style.STROKE; strokeWidth = 1.6f
        })
        c.drawText(title, rect.left + 12f, rect.top + 26f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.parseColor("#94A3B8"); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
        })
        c.drawText(value, rect.left + 12f, rect.top + 74f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color; textSize = 28f; typeface = Typeface.MONOSPACE
        })
        c.drawText(sub.take(20), rect.left + 12f, rect.bottom - 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.parseColor("#E2E8F0"); textSize = 14f
        })
    }

    private fun drawBriefing(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        drawTopHud(c, l, t, r, "BRIEFING VOCALE", Color.parseColor("#38BDF8"), if (briefingActive) "Lettura TTS in corso…" else "Pronto")
        val body = RectF(l, t + 58f, r, b)
        c.drawRoundRect(body, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 15, 23, 42) })
        c.drawRoundRect(body, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8"); style = Paint.Style.STROKE; strokeWidth = 1.8f
        })
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E2E8F0"); textSize = 19f }
        val lines = briefingLines.ifEmpty { listOf("Premi 'Ascolta Briefing' per leggere carburanti 30 km, percorso A→B e radar guida.") }
        var y = body.top + 44f
        lines.take(5).forEach { line ->
            c.drawText(line.take(56), body.left + 20f, y, p)
            y += 42f
        }
    }

    private fun drawWebcamPreview(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val bmp = previewBitmap
        if (bmp != null && !bmp.isRecycled) {
            c.drawBitmap(bmp, null, RectF(l, t, r, b), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        drawTopHud(c, l, t, r, "● LIVE CAM", Color.parseColor("#EF4444"), previewTitle.take(26))
    }
}
