package it.disint.copilota.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.*
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import it.disint.copilota.data.CopilotaApi
import it.disint.copilota.data.CopilotaPrefs
import it.disint.copilota.data.Fuel30Comparison
import kotlinx.coroutines.*
import java.util.Locale

class Fuel30Screen(carContext: CarContext) : Screen(carContext) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var selectedFuel: String = CopilotaPrefs.getDefaultFuel(carContext)
    private var data: Fuel30Comparison? = CopilotaSurfaceRenderer.fuelData
    private var loading: Boolean = data == null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { scope.cancel() }
        })
        loadData()
    }

    private fun cycleFuel() {
        val list = CopilotaPrefs.FUEL_TYPES
        val nextIdx = (list.indexOf(selectedFuel) + 1) % list.size
        selectedFuel = list[nextIdx]
        CopilotaPrefs.setDefaultFuel(carContext, selectedFuel)
        loadData()
    }

    private fun loadData() {
        loading = true
        CopilotaSurfaceRenderer.mode = SurfaceMode.FUEL30
        invalidate()
        val gps = CopilotaCarUtils.readGps(carContext)
        CopilotaSurfaceRenderer.directionLabel = gps.directionLabel
        CopilotaSurfaceRenderer.speedKmh = gps.speedKmh
        CopilotaSurfaceRenderer.gpsUpdatedHHmm = gps.updatedHHmm

        scope.launch {
            val (activeDest, fromMaps) = CopilotaApi.resolveActiveDestination(carContext, gps)
            var route = CopilotaSurfaceRenderer.routeData
            if (activeDest != null && (route == null || !route.dest.name.equals(activeDest.name, true))) {
                route = CopilotaApi.fetchRouteComparison(gps.lat, gps.lng, activeDest, fromMaps)
                CopilotaSurfaceRenderer.routeData = route
            }
            val res = CopilotaApi.fetchFuel30Comparison(
                gps = gps,
                fuel = selectedFuel,
                radiusKm = 25,
                activeDest = activeDest,
                routePolyline = route?.bestPolyline ?: emptyList()
            )
            data = res
            loading = false
            CopilotaSurfaceRenderer.fuelData = res
            CopilotaSurfaceRenderer.mode = SurfaceMode.FUEL30
            CopilotaSurfaceRenderer.render()
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val listBuilder = ItemList.Builder()
        val d = data

        if (loading && d == null) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Ricerca benzinai sul tragitto…")
                    .addText("Filtro $selectedFuel comodi avanti lungo la tua direzione")
                    .build()
            )
        } else if (d == null || d.bestZone == null) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Nessun impianto comodo trovato")
                    .addText("Riprova o cambia tipo carburante")
                    .build()
            )
        } else {
            // Mostra i 5 più economici COMODI sul tragitto (max 6 righe Android Auto)
            d.allZoneSorted.take(5).forEachIndexed { idx, st ->
                val price = st.priceFor(selectedFuel)
                val priceStr = price?.let { String.format(Locale.ITALY, "%.3f €/L", it) } ?: "N/D"
                val tag = if (idx == 0) "★ " else ""
                val routeBadge = st.routeTag.takeIf { it.isNotBlank() }?.let { "$it · " } ?: ""
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("$tag$priceStr · ${st.brand}")
                        .addText("${routeBadge}${st.city} · ${String.format(Locale.ITALY, "%.1f km", st.distKm)}")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, st.lat, st.lng, "${st.brand} ${st.city}")
                        }
                        .build()
                )
            }
            d.bestHighway?.let { hwy ->
                val hp = hwy.priceFor(selectedFuel)?.let { String.format(Locale.ITALY, "%.3f €/L", it) } ?: "N/D"
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("Autostrada: $hp · ${hwy.brand}")
                        .addText("${hwy.name} · ${String.format(Locale.ITALY, "%.1f km avanti", hwy.distKm)}")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, hwy.lat, hwy.lng, hwy.name)
                        }
                        .build()
                )
            }
        }

        val upd = d?.let { " · Agg. ${CopilotaCarUtils.formatTime(it.updatedAtMs)}" } ?: ""
        val listTemplate = ListTemplate.Builder()
            .setTitle("$selectedFuel$upd")
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Tipo: $selectedFuel")
                    .setOnClickListener { cycleFuel() }
                    .build()
            )
            .build()

        return MapWithContentTemplate.Builder()
            .setContentTemplate(listTemplate)
            .setActionStrip(actionStrip)
            .build()
    }
}
