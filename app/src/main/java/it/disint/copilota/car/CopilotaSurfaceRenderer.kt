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
    var fuelSortByDistance: Boolean = false
    var routeData: RouteComparison? = null
    var radarData: DrivingConditions? = null
    var directionLabel: String = "GPS LIVE"
    var speedKmh: Int = 0
    var gpsUpdatedHHmm: String = "—"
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

            // Calcolo area visibile sicura:
            // - A schermo intero con pannello sinistro aperto: va.left > 20% -> disegna a destra del pannello
            // - In Coolwalk split-screen (pannello collassato nell'icona ≡ in alto a sx): va.left ≈ 0 -> usa TUTTA la card sotto ≡!
            val va = visibleArea
            val isSplitOrFull = va != null && va.left <= w * 0.20f && va.width() >= w * 0.60f
            val left = when {
                va == null -> if (w < 680f) 14f else w * 0.48f
                isSplitOrFull -> va.left.toFloat() + 14f
                va.left > w * 0.20f -> va.left.toFloat() + 10f
                else -> va.left.toFloat() + 12f
            }
            val right = (va?.right?.toFloat() ?: w) - 12f
            val top = when {
                va == null -> if (w < 680f) 76f else 10f
                isSplitOrFull -> maxOf(va.top.toFloat() + 10f, 76f) // lascia spazio al pulsante ≡ in Coolwalk
                else -> va.top.toFloat() + 10f
            }
            val bottom = (va?.bottom?.toFloat() ?: h) - 12f
            if (right - left < 90f || bottom - top < 80f) return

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

    private fun drawFitText(
        c: Canvas,
        text: String,
        x: Float,
        y: Float,
        maxWidth: Float,
        basePaint: Paint,
        minSize: Float = 10f
    ) {
        if (text.isEmpty() || maxWidth <= 8f) return
        val p = Paint(basePaint)
        while (p.measureText(text) > maxWidth && p.textSize > minSize) {
            p.textSize -= 1f
        }
        var out = text
        if (p.measureText(out) > maxWidth) {
            val ell = "…"
            val ellW = p.measureText(ell)
            var end = out.length
            while (end > 1 && p.measureText(out, 0, end) + ellW > maxWidth) {
                end--
            }
            out = out.substring(0, end).trimEnd() + ell
        }
        c.drawText(out, x, y, p)
    }

    private fun drawWrappedText(
        c: Canvas,
        text: String,
        x: Float,
        startY: Float,
        maxWidth: Float,
        maxLines: Int,
        lineHeight: Float,
        paint: Paint
    ) {
        if (text.isEmpty() || maxWidth <= 10f) return
        val words = text.split(" ")
        val lines = mutableListOf<String>()
        var current = ""
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current = candidate
            } else {
                if (current.isNotEmpty()) lines.add(current)
                current = word
                if (lines.size == maxLines - 1) break
            }
        }
        if (current.isNotEmpty() && lines.size < maxLines) {
            val consumedWords = lines.sumOf { it.split(" ").size }
            val remaining = words.drop(consumedWords).joinToString(" ")
            lines.add(remaining)
        }
        lines.take(maxLines).forEachIndexed { idx, line ->
            drawFitText(c, line, x, startY + idx * lineHeight, maxWidth, paint, paint.textSize)
        }
    }

    private fun scaleFor(availW: Float, availH: Float): Float {
        val sw = availW / 440f
        val sh = availH / 320f
        return minOf(sw, sh).coerceIn(0.62f, 1.35f)
    }

    private fun formatUpdated(ms: Long?): String {
        val t = if (ms != null && ms > 0L) SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(ms))
        else SimpleDateFormat("HH:mm", Locale.ITALY).format(Date())
        return "Agg. $t"
    }

    private fun drawTopHud(
        c: Canvas,
        l: Float,
        t: Float,
        r: Float,
        s: Float,
        tag: String,
        tagColor: Int,
        mid: String,
        rightBadge: String
    ): Float {
        val barH = (36f * s).coerceIn(26f, 44f)
        val rect = RectF(l, t, r, t + barH)
        c.drawRoundRect(rect, barH / 2f, barH / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 15, 23, 42) })
        c.drawRoundRect(rect, barH / 2f, barH / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 1.4f
        })

        val pad = 12f * s
        val cy = t + barH * 0.65f

        val pTag = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tagColor
            textSize = (15f * s).coerceIn(10.5f, 19f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val tagMaxW = (r - l) * 0.34f
        drawFitText(c, tag, l + pad, cy, tagMaxW, pTag, 9.5f)
        val tagActualW = minOf(pTag.measureText(tag), tagMaxW)

        val pTime = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FBBF24")
            textSize = (14.5f * s).coerceIn(10.5f, 18f)
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.RIGHT
        }
        val timeW = pTime.measureText(rightBadge)
        c.drawText(rightBadge, r - pad, cy, pTime)

        val midLeft = l + pad + tagActualW + 8f * s
        val midRight = r - pad - timeW - 8f * s
        val midMaxW = midRight - midLeft
        if (midMaxW > 28f) {
            val pMid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#E2E8F0")
                textSize = (14f * s).coerceIn(10f, 17f)
            }
            drawFitText(c, mid, midLeft, cy, midMaxW, pMid, 9.5f)
        }
        return t + barH
    }

    private fun drawFuel30(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val w = r - l
        val h = b - t
        val s = scaleFor(w, h)
        val gap = (10f * s).coerceIn(6f, 14f)
        val data = fuelData

        val hudBot = drawTopHud(
            c, l, t, r, s,
            "BENZINAI COMODI",
            Color.parseColor("#34D399"),
            data?.fuel ?: "Caricamento…",
            formatUpdated(data?.updatedAtMs)
        )
        val bodyT = hudBot + gap
        val remH = b - bodyT
        val bannerH = (remH * 0.36f).coerceIn(54f, 92f)
        val bannerRect = RectF(l, bodyT, r, bodyT + bannerH)

        c.drawRoundRect(bannerRect, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 6, 78, 59) })
        c.drawRoundRect(bannerRect, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34D399"); style = Paint.Style.STROKE; strokeWidth = 1.6f
        })

        val pad = 12f * s
        val innerW = w - pad * 2
        val pSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#A7F3D0"); textSize = (12.5f * s).coerceIn(9.5f, 16f); typeface = Typeface.DEFAULT_BOLD }
        val pBig = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = (25f * s).coerceIn(16f, 34f); typeface = Typeface.DEFAULT_BOLD }
        val pSub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#D1FAE5"); textSize = (13.5f * s).coerceIn(10.5f, 18f) }

        if (data == null || data.bestZone == null) {
            drawFitText(c, "SCANSIONE SUL TRAGITTO…", l + pad, bodyT + bannerH * 0.38f, innerW, pSmall)
            drawFitText(c, "Ricerca distributori comodi GPS ($gpsUpdatedHHmm)", l + pad, bodyT + bannerH * 0.76f, innerW, pSub)
            return
        }

        val diff = data.diffPerLiter
        val save = data.savings50L
        drawFitText(c, "${data.scopeLabel} · ${data.totalZoneCount} ZONA · ${data.totalHighwayCount} AUTOSTR.", l + pad, bodyT + bannerH * 0.30f, innerW, pSmall)
        if (diff != null && diff > 0.01) {
            val headline = String.format(Locale.ITALY, "-%.2f €/L  (≈ %d € su 50 L)", diff, save ?: 0)
            drawFitText(c, headline, l + pad, bodyT + bannerH * 0.78f, innerW, pBig, 13f)
        } else {
            val zPrice = data.bestZone.priceFor(data.fuel) ?: 0.0
            val headline = String.format(Locale.ITALY, "%.3f €/L · Migliore sul tragitto", zPrice)
            drawFitText(c, headline, l + pad, bodyT + bannerH * 0.78f, innerW, pBig, 13f)
        }

        val cardT = bodyT + bannerH + gap
        val cardH = (b - cardT).coerceAtLeast(72f)
        val halfW = (w - gap) / 2f

        val nextSt = data.allAheadByDistance.firstOrNull()
        if (fuelSortByDistance && nextSt != null) {
            val nextTag = if (nextSt.isHighway) "Autostrada" else nextSt.routeTag.ifBlank { "Avanti" }
            drawInfoCard(
                c, RectF(l, cardT, l + halfW, cardT + cardH), s,
                "PROSSIMO SUL TRAGITTO",
                "${nextSt.brand} · ${nextSt.city.ifBlank { nextSt.name }}",
                String.format(Locale.ITALY, "%s · %.3f €/L", nextTag, nextSt.priceFor(data.fuel) ?: 0.0),
                String.format(Locale.ITALY, "%.1f km", nextSt.distKm),
                Color.parseColor("#38BDF8"),
                Color.argb(65, 14, 116, 144)
            )
            val tagStr = data.bestZone.routeTag.takeIf { it.isNotBlank() }?.let { "$it · " } ?: ""
            drawInfoCard(
                c, RectF(l + halfW + gap, cardT, r, cardT + cardH), s,
                "PIÙ ECONOMICO",
                "${data.bestZone.brand} · ${data.bestZone.city}",
                String.format(Locale.ITALY, "%s%.1f km", tagStr, data.bestZone.distKm),
                data.bestZone.priceFor(data.fuel)?.let { String.format(Locale.ITALY, "%.3f €", it) } ?: "N/D",
                Color.parseColor("#34D399"),
                Color.argb(55, 16, 185, 129)
            )
        } else {
            val tagStr = data.bestZone.routeTag.takeIf { it.isNotBlank() }?.let { "$it · " } ?: ""
            drawInfoCard(
                c, RectF(l, cardT, l + halfW, cardT + cardH), s,
                "MIGLIORE COMODO",
                "${data.bestZone.brand} · ${data.bestZone.city}",
                String.format(Locale.ITALY, "%s%.1f km", tagStr, data.bestZone.distKm),
                data.bestZone.priceFor(data.fuel)?.let { String.format(Locale.ITALY, "%.3f €", it) } ?: "N/D",
                Color.parseColor("#34D399"),
                Color.argb(55, 16, 185, 129)
            )

            val hwy = data.bestHighway
            drawInfoCard(
                c, RectF(l + halfW + gap, cardT, r, cardT + cardH), s,
                "AUTOSTRADA AVANTI",
                hwy?.let { "${it.brand} · ${it.name}" } ?: "Nessuna avanti",
                hwy?.let { String.format(Locale.ITALY, "%.1f km avanti", it.distKm) } ?: "Solo rete locale",
                hwy?.priceFor(data.fuel)?.let { String.format(Locale.ITALY, "%.3f €", it) } ?: "—",
                Color.parseColor("#F87171"),
                Color.argb(195, 30, 41, 59)
            )
        }
    }

    private fun drawInfoCard(
        c: Canvas,
        rect: RectF,
        s: Float,
        header: String,
        title: String,
        sub: String,
        bigValue: String,
        accent: Int,
        bgColor: Int
    ) {
        c.save()
        c.drawRoundRect(rect, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor })
        c.drawRoundRect(rect, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent; style = Paint.Style.STROKE; strokeWidth = 1.6f
        })
        c.clipRect(rect)

        val pad = (10f * s).coerceIn(6f, 14f)
        val maxW = rect.width() - pad * 2
        val h = rect.height()

        val pH = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; textSize = (12f * s).coerceIn(9f, 15f); typeface = Typeface.DEFAULT_BOLD }
        val pT = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = (15f * s).coerceIn(10.5f, 19f); typeface = Typeface.DEFAULT_BOLD }
        val pS = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#CBD5E1"); textSize = (12.5f * s).coerceIn(9.5f, 15f) }
        val pP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent; textSize = (26f * s).coerceIn(16f, 36f); typeface = Typeface.MONOSPACE }

        drawFitText(c, header, rect.left + pad, rect.top + h * 0.21f, maxW, pH, 8.5f)
        drawFitText(c, title, rect.left + pad, rect.top + h * 0.43f, maxW, pT, 9.5f)
        drawFitText(c, sub, rect.left + pad, rect.top + h * 0.62f, maxW, pS, 9f)
        drawFitText(c, bigValue, rect.left + pad, rect.bottom - h * 0.12f, maxW, pP, 13f)
        c.restore()
    }

    private fun drawRouteAB(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val w = r - l
        val h = b - t
        val s = scaleFor(w, h)
        val gap = (10f * s).coerceIn(6f, 14f)
        val rc = routeData

        val tagTitle = if (rc?.fromMaps == true) "MAPS A → B" else "PERCORSO A → B"
        val hudBot = drawTopHud(
            c, l, t, r, s,
            tagTitle,
            Color.parseColor("#FBBF24"),
            rc?.dest?.name ?: "Scegli B",
            formatUpdated(rc?.updatedAtMs)
        )
        val bodyT = hudBot + gap
        val remH = b - bodyT
        val mapH = (remH * 0.45f).coerceIn(68f, 145f)
        val box = RectF(l, bodyT, r, bodyT + mapH)

        c.save()
        c.drawRoundRect(box, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0C1526") })
        c.drawRoundRect(box, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(45, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 1.4f
        })
        c.clipRect(box)

        val pad = 12f * s
        val innerW = w - pad * 2
        val pLbl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = (15f * s).coerceIn(10.5f, 19f); typeface = Typeface.DEFAULT_BOLD }

        if (rc == null) {
            drawFitText(c, "A: GPS ($gpsUpdatedHHmm) → Imposta Punto B", l + pad, bodyT + mapH * 0.38f, innerW, pLbl)
            drawFitText(c, "Legge anche la meta attiva in Google Maps!", l + pad, bodyT + mapH * 0.72f, innerW, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#94A3B8"); textSize = (13.5f * s).coerceIn(10f, 17f)
            })
            c.restore()
            return
        }

        val srcPrefix = if (rc.fromMaps) "GPS → Maps: " else "A: GPS → B: "
        drawFitText(c, "$srcPrefix${rc.dest.name}", l + pad, bodyT + mapH * 0.26f, innerW, pLbl)

        val deltaTxt = rc.deltaMinutes?.let { d ->
            when {
                d < 0 -> "Statale ${-d} min PIÙ VELOCE e GRATIS!"
                d == 0 -> "Stesso tempo dell'autostrada, GRATIS!"
                else -> "Statale +$d min rispetto ad autostrada"
            }
        } ?: "Confronto autostrada vs statale"
        drawFitText(c, deltaTxt, l + pad, bodyT + mapH * 0.52f, innerW, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (rc.recommendAlternative) Color.parseColor("#34D399") else Color.parseColor("#FBBF24")
            textSize = (13.5f * s).coerceIn(10f, 16.5f)
            typeface = Typeface.DEFAULT_BOLD
        })

        val pathTop = Path().apply {
            moveTo(l + pad + 8f, bodyT + mapH * 0.74f)
            quadTo((l + r) / 2f, bodyT + mapH * 0.56f, r - pad - 8f, bodyT + mapH * 0.72f)
        }
        c.drawPath(pathTop, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (rc.recommendAlternative) Color.parseColor("#F59E0B") else Color.parseColor("#22C55E")
            style = Paint.Style.STROKE; strokeWidth = 5.5f * s; strokeCap = Paint.Cap.ROUND
        })

        val pathBot = Path().apply {
            moveTo(l + pad + 8f, bodyT + mapH * 0.84f)
            quadTo((l + r) / 2f, bodyT + mapH * 0.98f, r - pad - 8f, bodyT + mapH * 0.82f)
        }
        c.drawPath(pathBot, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            style = Paint.Style.STROKE; strokeWidth = 5f * s; strokeCap = Paint.Cap.ROUND
        })
        c.restore()

        val cardT = bodyT + mapH + gap
        val cardH = (b - cardT).coerceAtLeast(68f)
        val halfW = (w - gap) / 2f
        val hwy = rc.highway
        val alt = rc.alternative
        val deltaSub = rc.deltaMinutes?.let { d ->
            if (d <= 0) "Più veloce · Gratis" else "+$d min · Gratis"
        } ?: "Senza autostrada"

        drawInfoCard(
            c, RectF(l, cardT, l + halfW, cardT + cardH), s,
            "AUTOSTRADA",
            hwy?.let { String.format(Locale.ITALY, "%.0f km · Pedaggio", it.distanceKm) } ?: "N/D",
            if (!rc.recommendAlternative) "Consigliata" else "A pedaggio",
            hwy?.let { "${it.minutes} min" } ?: "—",
            if (!rc.recommendAlternative) Color.parseColor("#34D399") else Color.parseColor("#FBBF24"),
            Color.argb(195, 30, 41, 59)
        )

        drawInfoCard(
            c, RectF(l + halfW + gap, cardT, r, cardT + cardH), s,
            "STATALE GRATIS",
            alt?.let { String.format(Locale.ITALY, "%.0f km · No pedaggi", it.distanceKm) } ?: "N/D",
            if (rc.recommendAlternative) "★ Consigliata ($deltaSub)" else deltaSub,
            alt?.let { "${it.minutes} min" } ?: "—",
            Color.parseColor("#34D399"),
            Color.argb(50, 16, 185, 129)
        )
    }

    private fun drawRadar(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val w = r - l
        val h = b - t
        val s = scaleFor(w, h)
        val gap = (8f * s).coerceIn(6f, 12f)
        val d = radarData

        val hudBot = drawTopHud(
            c, l, t, r, s,
            "RADAR GUIDA",
            Color.parseColor("#C084FC"),
            "$directionLabel · $speedKmh km/h",
            formatUpdated(d?.updatedAtMs)
        )
        val bodyT = hudBot + gap
        val remH = b - bodyT
        val ch = (remH * 0.56f).coerceIn(72f, 130f)
        val cw = (w - gap * 2f) / 3f

        val windColor = if (d?.windAlert == true) Color.parseColor("#EF4444") else Color.parseColor("#34D399")
        val iceColor = if (d?.iceRisk == true) Color.parseColor("#38BDF8") else Color.parseColor("#60A5FA")

        drawMiniMetric(c, RectF(l, bodyT, l + cw, bodyT + ch), s,
            "VENTO / RAFFICHE",
            d?.let { "${it.gustKmh} km/h" } ?: "—",
            if (d?.windAlert == true) "Attenz. viadotti" else "Vento ${d?.windKmh ?: 0} km/h",
            windColor)

        drawMiniMetric(c, RectF(l + cw + gap, bodyT, l + cw * 2 + gap, bodyT + ch), s,
            "TEMP / GHIACCIO",
            d?.let { String.format(Locale.ITALY, "%.0f°C", it.tempC) } ?: "—",
            if (d?.iceRisk == true) "Rischio ghiaccio" else "Asfalto regolare",
            iceColor)

        drawMiniMetric(c, RectF(l + (cw + gap) * 2, bodyT, r, bodyT + ch), s,
            "VISIBILITÀ",
            d?.let { String.format(Locale.ITALY, "%.0f km", it.visibilityKm) } ?: "—",
            d?.weatherDesc ?: "Caricamento…",
            Color.parseColor("#A78BFA"))

        val stripT = bodyT + ch + gap
        val strip = RectF(l, stripT, r, b)
        c.save()
        c.drawRoundRect(strip, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 15, 23, 42) })
        c.drawRoundRect(strip, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 167, 139, 250); style = Paint.Style.STROKE; strokeWidth = 1.4f
        })
        c.clipRect(strip)

        val pad = 10f * s
        val innerW = strip.width() - pad * 2
        val sh = strip.height()
        drawFitText(c, "WEBCAM AVANTI · $directionLabel (GPS $gpsUpdatedHHmm)", strip.left + pad, strip.top + sh * 0.36f, innerW, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = (14f * s).coerceIn(10f, 17f); typeface = Typeface.DEFAULT_BOLD
        }, 9.5f)
        drawFitText(c, "Seleziona una webcam a sinistra per lo snapshot live", strip.left + pad, strip.top + sh * 0.74f, innerW, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1"); textSize = (13f * s).coerceIn(9.5f, 16f)
        }, 9f)
        c.restore()
    }

    private fun drawMiniMetric(c: Canvas, rect: RectF, s: Float, title: String, value: String, sub: String, accentColor: Int) {
        c.save()
        c.drawRoundRect(rect, 11f, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 30, 41, 59) })
        c.drawRoundRect(rect, 11f, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor; style = Paint.Style.STROKE; strokeWidth = 1.5f
        })
        c.clipRect(rect)

        val pad = (8f * s).coerceIn(6f, 12f)
        val maxW = rect.width() - pad * 2
        val h = rect.height()

        drawFitText(c, title, rect.left + pad, rect.top + h * 0.24f, maxW, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#94A3B8"); textSize = (11f * s).coerceIn(8.5f, 13.5f); typeface = Typeface.DEFAULT_BOLD
        }, 8f)

        drawFitText(c, value, rect.left + pad, rect.top + h * 0.62f, maxW, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor; textSize = (23f * s).coerceIn(14f, 28f); typeface = Typeface.MONOSPACE
        }, 12f)

        drawFitText(c, sub, rect.left + pad, rect.bottom - h * 0.14f, maxW, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0"); textSize = (11.5f * s).coerceIn(8.5f, 14f)
        }, 8f)
        c.restore()
    }

    private fun drawBriefing(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val w = r - l
        val h = b - t
        val s = scaleFor(w, h)
        val gap = (10f * s).coerceIn(6f, 14f)

        val hudBot = drawTopHud(
            c, l, t, r, s,
            "BRIEFING VOCALE",
            Color.parseColor("#38BDF8"),
            if (briefingActive) "Lettura TTS…" else "Pronto",
            formatUpdated(null)
        )
        val body = RectF(l, hudBot + gap, r, b)
        c.save()
        c.drawRoundRect(body, 14f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 15, 23, 42) })
        c.drawRoundRect(body, 14f, 14f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#38BDF8"); style = Paint.Style.STROKE; strokeWidth = 1.6f
        })
        c.clipRect(body)

        val pad = 12f * s
        val maxW = body.width() - pad * 2
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E2E8F0"); textSize = (14.5f * s).coerceIn(10.5f, 18f) }
        val lines = briefingLines.ifEmpty { listOf("Premi Briefing TTS per leggere benzinai sul tragitto, percorso A→B e radar guida.") }
        val stepY = (body.height() - pad * 2) / maxOf(lines.size, 3)
        var y = body.top + pad + p.textSize
        lines.take(4).forEach { line ->
            drawWrappedText(c, line, body.left + pad, y, maxW, 2, p.textSize * 1.25f, p)
            y += stepY
        }
        c.restore()
    }

    private fun drawWebcamPreview(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val w = r - l
        val h = b - t
        val s = scaleFor(w, h)
        val bmp = previewBitmap
        if (bmp != null && !bmp.isRecycled) {
            c.drawBitmap(bmp, null, RectF(l, t, r, b), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        drawTopHud(c, l, t, r, s, "● LIVE CAM", Color.parseColor("#EF4444"), previewTitle, formatUpdated(null))
    }
}
