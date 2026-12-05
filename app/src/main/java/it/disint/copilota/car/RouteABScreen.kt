package it.disint.copilota.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.*
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import it.disint.copilota.data.CopilotaApi
import it.disint.copilota.data.CopilotaPrefs
import it.disint.copilota.data.MapsNavSync
import it.disint.copilota.data.RouteComparison
import it.disint.copilota.data.SavedDestination
import kotlinx.coroutines.*
import java.util.Locale

class RouteABScreen(carContext: CarContext) : Screen(carContext) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeDest: SavedDestination? = CopilotaPrefs.getActiveDestination(carContext)
    private var comparison: RouteComparison? = CopilotaSurfaceRenderer.routeData
    private var loading: Boolean = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                syncAndCompute(forceRefresh = false)
            }

            override fun onDestroy(owner: LifecycleOwner) { scope.cancel() }
        })
        CopilotaSurfaceRenderer.mode = SurfaceMode.ROUTE_AB
        CopilotaSurfaceRenderer.render()
        syncAndCompute(forceRefresh = true)
    }

    private fun syncAndCompute(forceRefresh: Boolean) {
        MapsNavSync.rescanNow(carContext)
        val gps = CopilotaCarUtils.readGps(carContext)
        CopilotaSurfaceRenderer.gpsUpdatedHHmm = gps.updatedHHmm
        scope.launch {
            val (resolved, fromMaps) = CopilotaApi.resolveActiveDestination(carContext, gps)
            if (resolved != null) {
                val changed = !resolved.name.equals(activeDest?.name, ignoreCase = true)
                if (forceRefresh || changed || comparison == null) {
                    computeRoute(resolved, fromMaps = fromMaps)
                    return@launch
                }
            }
            CopilotaSurfaceRenderer.mode = SurfaceMode.ROUTE_AB
            CopilotaSurfaceRenderer.render()
            invalidate()
        }
    }

    private fun computeRoute(dest: SavedDestination, fromMaps: Boolean = false) {
        loading = true
        activeDest = dest
        if (!fromMaps) {
            CopilotaPrefs.setActiveDestination(carContext, dest)
        }
        CopilotaSurfaceRenderer.mode = SurfaceMode.ROUTE_AB
        invalidate()

        val gps = CopilotaCarUtils.readGps(carContext)
        CopilotaSurfaceRenderer.gpsUpdatedHHmm = gps.updatedHHmm
        scope.launch {
            val res = CopilotaApi.fetchRouteComparison(gps.lat, gps.lng, dest, fromMaps = fromMaps)
            comparison = res
            loading = false
            CopilotaSurfaceRenderer.routeData = res
            CopilotaSurfaceRenderer.mode = SurfaceMode.ROUTE_AB
            CopilotaSurfaceRenderer.render()
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val listBuilder = ItemList.Builder()

        listBuilder.addItem(
            Row.Builder()
                .setTitle("📍 Scegli / Detta Punto B")
                .addText("Ricerca vocale o lettura automatica da Google Maps")
                .setOnClickListener {
                    screenManager.push(DestinationSearchScreen(carContext) { chosen ->
                        computeRoute(chosen, fromMaps = false)
                    })
                }
                .build()
        )

        val rc = comparison
        if (loading) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Calcolo verso ${activeDest?.name ?: ""}…")
                    .addText("Confronto Autostrada vs Statale Gratis")
                    .build()
            )
        } else if (rc != null) {
            rc.highway?.let { hwy ->
                val tag = if (!rc.recommendAlternative) "★ " else ""
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("${tag}▶ Autostrada: ${hwy.minutes} min")
                        .addText("${String.format(Locale.ITALY, "%.0f km", hwy.distanceKm)} · Pedaggio · Tocca per navigare")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, rc.dest.lat, rc.dest.lng, rc.dest.name, avoidTolls = false)
                        }
                        .build()
                )
            }
            rc.alternative?.let { alt ->
                val tag = if (rc.recommendAlternative) "★ " else ""
                val deltaStr = rc.deltaMinutes?.let { d ->
                    when {
                        d < 0 -> "${-d} min più veloce"
                        d == 0 -> "stesso tempo"
                        else -> "+$d min"
                    }
                } ?: "no pedaggi"
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("${tag}▶ Statale: ${alt.minutes} min (Gratis)")
                        .addText("${String.format(Locale.ITALY, "%.0f km", alt.distanceKm)} · $deltaStr · Evita pedaggi")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, rc.dest.lat, rc.dest.lng, rc.dest.name, avoidTolls = true)
                        }
                        .build()
                )
            }
        }

        val usedRows = 1 + (if (loading) 1 else (if (rc?.highway != null) 1 else 0) + (if (rc?.alternative != null) 1 else 0))
        val slotsLeft = (6 - usedRows).coerceAtLeast(0)
        CopilotaPrefs.getRecents(carContext)
            .filterNot { it.name.equals(activeDest?.name, ignoreCase = true) }
            .take(slotsLeft)
            .forEach { rec ->
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("Recente: ${rec.name}")
                        .addText(rec.subtitle)
                        .setOnClickListener { computeRoute(rec, fromMaps = false) }
                        .build()
                )
            }

        val upd = rc?.let { " · ${CopilotaCarUtils.formatTime(it.updatedAtMs)}" } ?: ""
        val prefix = if (rc?.fromMaps == true) "Maps → " else "A → "
        val title = activeDest?.let { "$prefix${it.name.take(15)}$upd" } ?: "Percorso A → B"

        val listTemplate = ListTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Aggiorna")
                    .setOnClickListener { syncAndCompute(forceRefresh = true) }
                    .build()
            )
            .build()

        return MapWithContentTemplate.Builder()
            .setContentTemplate(listTemplate)
            .setActionStrip(actionStrip)
            .build()
    }
}

class DestinationSearchScreen(
    carContext: CarContext,
    private val onSelected: (SavedDestination) -> Unit
) : Screen(carContext) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var searchJob: Job? = null
    private var results: List<SavedDestination> = CopilotaPrefs.getRecents(carContext)
    private var isSearching: Boolean = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { scope.cancel() }
        })
    }

    private fun performSearch(query: String) {
        searchJob?.cancel()
        val q = query.trim()
        if (q.length < 2) {
            results = CopilotaPrefs.getRecents(carContext)
            isSearching = false
            invalidate()
            return
        }
        isSearching = true
        invalidate()
        val gps = CopilotaCarUtils.readGps(carContext)
        searchJob = scope.launch {
            delay(350)
            val found = CopilotaApi.searchPlaces(carContext, q, gps.lat, gps.lng)
            results = found
            isSearching = false
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val listBuilder = ItemList.Builder()
        if (results.isEmpty() && !isSearching) {
            listBuilder.setNoItemsMessage("Nessun luogo trovato. Prova con un'altra città o via.")
        } else {
            results.take(6).forEach { dest ->
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle(dest.name)
                        .addText(dest.subtitle)
                        .setOnClickListener {
                            onSelected(dest)
                            screenManager.pop()
                        }
                        .build()
                )
            }
        }

        return SearchTemplate.Builder(
            object : SearchTemplate.SearchCallback {
                override fun onSearchTextChanged(searchText: String) {
                    performSearch(searchText)
                }

                override fun onSearchSubmitted(searchText: String) {
                    performSearch(searchText)
                }
            }
        )
            .setHeaderAction(Action.BACK)
            .setSearchHint("Detta o scrivi destinazione (Punto B)")
            .setShowKeyboardByDefault(true)
            .setLoading(isSearching)
            .apply {
                if (!isSearching) setItemList(listBuilder.build())
            }
            .build()
    }
}
