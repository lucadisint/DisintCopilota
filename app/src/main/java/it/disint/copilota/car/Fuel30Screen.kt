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
    private var sortByDistance: Boolean = false // false = Più economici, true = Più vicini in ordine sul tragitto!
    private var data: Fuel30Comparison? = CopilotaSurfaceRenderer.fuelData
    private var loading: Boolean = data == null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                CopilotaSurfaceRenderer.fuelSortByDistance = false
                scope.cancel()
            }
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

    private fun toggleSort() {
        sortByDistance = !sortByDistance
        CopilotaSurfaceRenderer.fuelSortByDistance = sortByDistance
        CopilotaSurfaceRenderer.render()
        invalidate()
    }

    private fun loadData() {
        loading = true
        CopilotaSurfaceRenderer.mode = SurfaceMode.FUEL30
        CopilotaSurfaceRenderer.fuelSortByDistance = sortByDistance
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
            CopilotaSurfaceRenderer.fuelSortByDistance = sortByDistance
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
        } else if (d == null || (d.bestZone == null && d.allAheadByDistance.isEmpty())) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Nessun impianto comodo trovato")
                    .addText("Riprova o cambia tipo carburante")
                    .build()
            )
        } else if (sortByDistance) {
            // Modalità PIÙ VICINI LUNGO IL TRAGITTO: in ordine crescente di km (inclusa autostrada sul percorso!)
            val upcoming = d.allAheadByDistance.ifEmpty { d.allZoneSorted.sortedBy { it.distKm } }
            upcoming.take(6).forEachIndexed { idx, st ->
                val price = st.priceFor(selectedFuel)
                val priceStr = price?.let { String.format(Locale.ITALY, "%.3f €/L", it) } ?: "N/D"
                val distStr = String.format(Locale.ITALY, "%.1f km", st.distKm)
                val badge = when {
                    st.isHighway -> "Autostrada"
                    st.routeTag.isNotBlank() -> st.routeTag
                    else -> "Avanti"
                }
                val prefix = if (idx == 0) "▶ PROSSIMO · " else ""
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("$prefix$distStr · ${st.brand} ($priceStr)")
                        .addText("$badge · ${st.city.ifBlank { st.name }} · Tocca per navigare")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, st.lat, st.lng, "${st.brand} ${st.city}")
                        }
                        .build()
                )
            }
        } else {
            // Modalità PIÙ ECONOMICI COMODI (max 5 in zona + 1 confronto autostrada)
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

        val modeTxt = if (sortByDistance) "Vicini" else "Economici"
        val upd = d?.let { " · ${CopilotaCarUtils.formatTime(it.updatedAtMs)}" } ?: ""
        val listTemplate = ListTemplate.Builder()
            .setTitle("$selectedFuel · $modeTxt$upd")
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()

        // ActionStrip: 1 azione testo (Tipo carburante) + 1 azione solo-icona (km / €)
        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Tipo: $selectedFuel")
                    .setOnClickListener { cycleFuel() }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setIcon(CopilotaCarUtils.actionSortBadge(if (sortByDistance) "€" else "km"))
                    .setOnClickListener { toggleSort() }
                    .build()
            )
            .build()

        return MapWithContentTemplate.Builder()
            .setContentTemplate(listTemplate)
            .setActionStrip(actionStrip)
            .build()
    }
}
