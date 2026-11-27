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
        val gps = CopilotaCarUtils.readGps(carContext)
        val fuel = CopilotaPrefs.getDefaultFuel(carContext)
        val activeDest = CopilotaPrefs.getActiveDestination(carContext)

        CopilotaSurfaceRenderer.directionLabel = gps.directionLabel
        CopilotaSurfaceRenderer.speedKmh = gps.speedKmh
        CopilotaSurfaceRenderer.mode = SurfaceMode.FUEL30
        CopilotaSurfaceRenderer.render()

        scope.launch {
            val fuelJob = async { CopilotaApi.fetchFuel30Comparison(gps.lat, gps.lng, fuel, 30) }
            val radarJob = async { CopilotaApi.fetchDrivingConditions(gps.lat, gps.lng) }
            val routeJob = activeDest?.let { dest ->
                async { CopilotaApi.fetchRouteComparison(gps.lat, gps.lng, dest) }
            }

            CopilotaSurfaceRenderer.fuelData = fuelJob.await()
            CopilotaSurfaceRenderer.radarData = radarJob.await()
            if (routeJob != null) {
                CopilotaSurfaceRenderer.routeData = routeJob.await()
            }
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
            val l1 = if (save != null && save > 1) {
                "${fuel.fuel} 30 km: ${fuel.bestZone.brand} ${String.format(Locale.ITALY, "%.3f", p)} € (-$save € vs autostrada)"
            } else {
                "${fuel.fuel} 30 km: ${fuel.bestZone.brand} a ${String.format(Locale.ITALY, "%.3f", p)} €"
            }
            lines.add("1. $l1")
            speech.append("Carburanti nel raggio di 30 chilometri: il più economico è ${fuel.bestZone.brand} a ${fuel.bestZone.city} a ${String.format(Locale.ITALY, "%.2f", p)} euro al litro. ")
            if (save != null && save > 1) {
                speech.append("Risparmi circa $save euro sul pieno rispetto all'autostrada. ")
            }
        } else {
            lines.add("1. Carburanti 30 km: dati in aggiornamento")
        }

        if (route != null) {
            val best = if (route.recommendAlternative) route.alternative else route.highway
            lines.add("2. Meta ${route.dest.name}: ${best?.label ?: "OK"} (${best?.minutes ?: 0} min)")
            speech.append("Verso ${route.dest.name}: consigliata ${best?.label ?: "la via principale"}, circa ${best?.minutes ?: 0} minuti. ")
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
                .setTitle("Benzina 30 km")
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
