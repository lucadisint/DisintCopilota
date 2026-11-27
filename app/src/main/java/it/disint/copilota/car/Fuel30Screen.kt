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
        scope.launch {
            val res = CopilotaApi.fetchFuel30Comparison(gps.lat, gps.lng, selectedFuel, 30)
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
                    .setTitle("Scansione raggio 30 km…")
                    .addText("Ricerca $selectedFuel in zona e autostrada")
                    .build()
            )
        } else if (d == null || d.bestZone == null) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Nessun impianto trovato")
                    .addText("Riprova o cambia tipo carburante")
                    .build()
            )
        } else {
            // Mostra i 5 più economici in zona (max 6 righe Android Auto)
            d.allZoneSorted.take(5).forEachIndexed { idx, st ->
                val price = st.priceFor(selectedFuel)
                val priceStr = price?.let { String.format(Locale.ITALY, "%.3f €/L", it) } ?: "N/D"
                val tag = if (idx == 0) "★ MIGLIORE · " else ""
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("$tag$priceStr · ${st.brand}")
                        .addText("${st.city} · ${String.format(Locale.ITALY, "%.1f km", st.distKm)} · Tocca per navigare")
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
                        .addText("${hwy.name} · ${String.format(Locale.ITALY, "%.1f km", hwy.distKm)}")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, hwy.lat, hwy.lng, hwy.name)
                        }
                        .build()
                )
            }
        }

        val listTemplate = ListTemplate.Builder()
            .setTitle("$selectedFuel · 30 km")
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
