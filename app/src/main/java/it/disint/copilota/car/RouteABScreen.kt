package it.disint.copilota.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.*
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import it.disint.copilota.data.CopilotaApi
import it.disint.copilota.data.CopilotaPrefs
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
                val latest = CopilotaPrefs.getActiveDestination(carContext)
                if (latest != null && latest != activeDest) {
                    activeDest = latest
                    computeRoute(latest)
                } else if (activeDest != null && comparison == null) {
                    computeRoute(activeDest!!)
                } else {
                    CopilotaSurfaceRenderer.mode = SurfaceMode.ROUTE_AB
                    CopilotaSurfaceRenderer.render()
                }
            }

            override fun onDestroy(owner: LifecycleOwner) { scope.cancel() }
        })
        CopilotaSurfaceRenderer.mode = SurfaceMode.ROUTE_AB
        CopilotaSurfaceRenderer.render()
        activeDest?.let { computeRoute(it) }
    }

    private fun computeRoute(dest: SavedDestination) {
        loading = true
        activeDest = dest
        CopilotaPrefs.setActiveDestination(carContext, dest)
        CopilotaSurfaceRenderer.mode = SurfaceMode.ROUTE_AB
        invalidate()

        val gps = CopilotaCarUtils.readGps(carContext)
        scope.launch {
            val res = CopilotaApi.fetchRouteComparison(gps.lat, gps.lng, dest)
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

        // Prima riga sempre fissa: Cerca / Detta Punto B
        listBuilder.addItem(
            Row.Builder()
                .setTitle("📍 Scegli / Detta Punto B")
                .addText("Ricerca vocale o tastiera (qualsiasi meta)")
                .setOnClickListener {
                    screenManager.push(DestinationSearchScreen(carContext) { chosen ->
                        computeRoute(chosen)
                    })
                }
                .build()
        )

        val rc = comparison
        if (loading) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Calcolo percorso verso ${activeDest?.name ?: ""}…")
                    .addText("Confronto Autostrada vs Statale in corso")
                    .build()
            )
        } else if (rc != null) {
            rc.highway?.let { hwy ->
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("▶ Autostrada: ${hwy.minutes} min")
                        .addText("${String.format(Locale.ITALY, "%.0f km", hwy.distanceKm)} · Tocca per avviare navigatore")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, rc.dest.lat, rc.dest.lng, rc.dest.name, avoidTolls = false)
                        }
                        .build()
                )
            }
            rc.alternative?.let { alt ->
                val tag = if (rc.recommendAlternative) "★ " else ""
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("${tag}▶ Statale: ${alt.minutes} min (Gratis)")
                        .addText("${String.format(Locale.ITALY, "%.0f km", alt.distanceKm)} · Evita pedaggi")
                        .setOnClickListener {
                            CopilotaCarUtils.navigateTo(carContext, rc.dest.lat, rc.dest.lng, rc.dest.name, avoidTolls = true)
                        }
                        .build()
                )
            }
        }

        // Aggiungi recenti fino a max 6 righe totali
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
                        .setOnClickListener { computeRoute(rec) }
                        .build()
                )
            }

        val listTemplate = ListTemplate.Builder()
            .setTitle(activeDest?.let { "A → ${it.name}" } ?: "Percorso A → B")
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()

        return MapWithContentTemplate.Builder()
            .setContentTemplate(listTemplate)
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
