package it.disint.copilota.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.model.*
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import it.disint.copilota.data.CopilotaApi
import it.disint.copilota.data.CopilotaPrefs
import it.disint.copilota.data.MapsNavSync
import kotlinx.coroutines.*
import java.util.Locale

class HomeScreen(carContext: CarContext) : Screen(carContext) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                refreshAll()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                scope.cancel()
            }
        })
        refreshAll()
    }

    private fun refreshAll() {
        MapsNavSync.rescanNow(carContext)
        val gps = CopilotaCarUtils.readGps(carContext)
        val fuel = CopilotaPrefs.getDefaultFuel(carContext)

        CopilotaSurfaceRenderer.directionLabel = gps.directionLabel
        CopilotaSurfaceRenderer.speedKmh = gps.speedKmh
        CopilotaSurfaceRenderer.gpsUpdatedHHmm = gps.updatedHHmm
        CopilotaSurfaceRenderer.mode = SurfaceMode.FUEL30
        CopilotaSurfaceRenderer.render()

        scope.launch {
            val (activeDest, fromMaps) = CopilotaApi.resolveActiveDestination(carContext, gps)
            val radarJob = async { CopilotaApi.fetchDrivingConditions(gps.lat, gps.lng) }
            val routeJob = activeDest?.let { dest ->
                async { CopilotaApi.fetchRouteComparison(gps.lat, gps.lng, dest, fromMaps) }
            }

            val routeRes = routeJob?.await()
            if (routeRes != null) {
                CopilotaSurfaceRenderer.routeData = routeRes
            }
            val fuelRes = CopilotaApi.fetchFuel30Comparison(
                gps = gps,
                fuel = fuel,
                radiusKm = 25,
                activeDest = activeDest,
                routePolyline = routeRes?.bestPolyline ?: emptyList()
            )

            CopilotaSurfaceRenderer.fuelData = fuelRes
            CopilotaSurfaceRenderer.radarData = radarJob.await()
            val freshGps = CopilotaCarUtils.readGps(carContext)
            CopilotaSurfaceRenderer.directionLabel = freshGps.directionLabel
            CopilotaSurfaceRenderer.speedKmh = freshGps.speedKmh
            CopilotaSurfaceRenderer.gpsUpdatedHHmm = freshGps.updatedHHmm
            CopilotaSurfaceRenderer.render()
            invalidate()
        }
    }

    private fun playBriefing() {
        val fuel = CopilotaSurfaceRenderer.fuelData
        val route = CopilotaSurfaceRenderer.routeData
        val radar = CopilotaSurfaceRenderer.radarData

        val lines = mutableListOf<String>()
        val speech = StringBuilder("Briefing Disint Copilota. ")

        if (fuel?.bestZone != null) {
            val p = fuel.bestZone.priceFor(fuel.fuel)
            val save = fuel.savings50L
            val tag = fuel.bestZone.routeTag.ifBlank { "comodo" }
            val l1 = if (save != null && save > 1) {
                "${fuel.fuel} ($tag): ${fuel.bestZone.brand} ${String.format(Locale.ITALY, "%.3f", p)} € (-$save € vs autostrada)"
            } else {
                "${fuel.fuel} ($tag): ${fuel.bestZone.brand} a ${String.format(Locale.ITALY, "%.3f", p)} €"
            }
            lines.add("1. $l1")
            speech.append("Carburanti sul tuo tragitto: il più economico è ${fuel.bestZone.brand} a ${fuel.bestZone.city}, a ${String.format(Locale.ITALY, "%.1f", fuel.bestZone.distKm)} chilometri, ${String.format(Locale.ITALY, "%.2f", p)} euro al litro. ")
            if (save != null && save > 1) {
                speech.append("Risparmi circa $save euro sul pieno rispetto all'autostrada. ")
            }
        } else {
            lines.add("1. Carburanti sul tragitto: dati in aggiornamento")
        }

        if (route != null) {
            val hwy = route.highway
            val alt = route.alternative
            val delta = route.deltaMinutes
            val summary = when {
                hwy != null && alt != null && delta != null -> {
                    val sign = if (delta >= 0) "+$delta" else "$delta"
                    "Autostrada ${hwy.minutes} min · Statale ${alt.minutes} min ($sign min, gratis)"
                }
                hwy != null -> "Autostrada ${hwy.minutes} min"
                alt != null -> "Statale ${alt.minutes} min"
                else -> "Calcolo non disponibile"
            }
            lines.add("2. Meta ${route.dest.name}: $summary")
            if (hwy != null && alt != null) {
                val advice = if (route.recommendAlternative) "Consigliata la statale gratuita" else "Più veloce l'autostrada"
                speech.append("Verso ${route.dest.name}: autostrada ${hwy.minutes} minuti, statale gratuita ${alt.minutes} minuti. $advice. ")
            } else if (hwy != null) {
                speech.append("Verso ${route.dest.name}: circa ${hwy.minutes} minuti in autostrada. ")
            }
        } else {
            lines.add("2. Percorso A → B: nessuna meta impostata")
        }

        if (radar != null) {
            val alertStr = when {
                radar.windAlert -> "Attenzione raffiche a ${radar.gustKmh} km/h!"
                radar.iceRisk -> "Rischio ghiaccio (${radar.tempC.toInt()} gradi)!"
                else -> "${radar.weatherDesc}, ${radar.tempC.toInt()}°C, vento ${radar.windKmh} km/h"
            }
            lines.add("3. Radar Guida: $alertStr")
            speech.append("Condizioni guida: $alertStr.")
        }

        CopilotaSurfaceRenderer.mode = SurfaceMode.BRIEFING
        CopilotaSurfaceRenderer.briefingLines = lines
        CopilotaSurfaceRenderer.briefingActive = true
        CopilotaSurfaceRenderer.render()
        CopilotaCarUtils.speak(carContext, speech.toString())
        CarToast.makeText(carContext, "Briefing vocale avviato", CarToast.LENGTH_SHORT).show()
    }

    override fun onGetTemplate(): Template {
        val gridBuilder = ItemList.Builder()

        gridBuilder.addItem(
            GridItem.Builder()
                .setTitle("Benzina Avanti")
                .setImage(CopilotaCarUtils.badgeIcon("⛽", "#34D399"))
                .setOnClickListener {
                    screenManager.push(Fuel30Screen(carContext))
                }
                .build()
        )

        gridBuilder.addItem(
            GridItem.Builder()
                .setTitle("Percorso A → B")
                .setImage(CopilotaCarUtils.badgeIcon("A→B", "#FBBF24"))
                .setOnClickListener {
                    screenManager.push(RouteABScreen(carContext))
                }
                .build()
        )

        gridBuilder.addItem(
            GridItem.Builder()
                .setTitle("Radar Guida")
                .setImage(CopilotaCarUtils.badgeIcon("◎", "#C084FC"))
                .setOnClickListener {
                    screenManager.push(RadarScreen(carContext))
                }
                .build()
        )

        gridBuilder.addItem(
            GridItem.Builder()
                .setTitle("Briefing TTS")
                .setImage(CopilotaCarUtils.badgeIcon("▶", "#38BDF8"))
                .setOnClickListener {
                    playBriefing()
                }
                .build()
        )

        val grid = GridTemplate.Builder()
            .setTitle("Disint Copilota")
            .setHeaderAction(Action.APP_ICON)
            .setSingleList(gridBuilder.build())
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Aggiorna")
                    .setOnClickListener { refreshAll() }
                    .build()
            )
            .build()

        return MapWithContentTemplate.Builder()
            .setContentTemplate(grid)
            .setActionStrip(actionStrip)
            .build()
    }
}
