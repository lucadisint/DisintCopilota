package it.disint.copilota

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import it.disint.copilota.car.CopilotaCarUtils
import it.disint.copilota.data.*
import kotlinx.coroutines.*
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private enum class Tab { FUEL, ROUTE, RADAR, BRIEFING }
    private var currentTab: Tab = Tab.FUEL

    private lateinit var contentContainer: LinearLayout
    private lateinit var subtitleHeader: TextView
    private lateinit var tabButtons: Map<Tab, TextView>

    private var fuelData: Fuel30Comparison? = null
    private var routeData: RouteComparison? = null
    private var radarData: DrivingConditions? = null
    private var camsList: List<CamItem> = emptyList()
    private var selectedFuel: String = "Benzina"
    private var sortFuelByDist: Boolean = false
    private var isLoading: Boolean = false
    private var lastSyncMs: Long = 0L

    private val gpsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        CopilotaCarUtils.startLiveGps(this)
        loadAllData()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedFuel = CopilotaPrefs.getDefaultFuel(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A101D"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(16), dp(36), dp(16), dp(14))
        }
        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleBox.addView(TextView(this).apply {
            text = "Disint Copilota"
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        subtitleHeader = TextView(this).apply {
            text = "Smartphone & Android Auto · GPS Live"
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        titleBox.addView(subtitleHeader)

        val btnRefresh = TextView(this).apply {
            text = "↻ Aggiorna"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#34D399"))
            background = pillBg("#112A28", "#34D399", 20)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            setOnClickListener { loadAllData() }
        }
        topBar.addView(titleBox)
        topBar.addView(btnRefresh)
        root.addView(topBar)

        // Scrollable Body
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = true
        }
        contentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(20))
        }
        scroll.addView(contentContainer)
        root.addView(scroll)

        // Bottom Navigation Bar
        val bottomNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#070B14"))
            setPadding(dp(8), dp(8), dp(8), dp(16))
        }
        val bFuel = makeTabButton("⛽\nAvanti", Tab.FUEL)
        val bRoute = makeTabButton("🛣\nA → B", Tab.ROUTE)
        val bRadar = makeTabButton("◎\nRadar", Tab.RADAR)
        val bBrief = makeTabButton("🔊\nVocale", Tab.BRIEFING)
        tabButtons = mapOf(
            Tab.FUEL to bFuel,
            Tab.ROUTE to bRoute,
            Tab.RADAR to bRadar,
            Tab.BRIEFING to bBrief
        )
        tabButtons.values.forEach { bottomNav.addView(it) }
        root.addView(bottomNav)

        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(16), sys.top + dp(12), dp(16), dp(12))
            bottomNav.setPadding(dp(8), dp(8), dp(8), sys.bottom + dp(10))
            insets
        }

        handleSharedIntent(intent)
        updateTabStyles()
        renderCurrentTab()
    }

    override fun onResume() {
        super.onResume()
        if (hasGpsPermission()) CopilotaCarUtils.startLiveGps(this)
        loadAllData()
    }

    override fun onPause() {
        super.onPause()
        CopilotaCarUtils.stopLiveGps()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSharedIntent(intent)
    }

    private fun handleSharedIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val query = shared.lines().firstOrNull { it.isNotBlank() && !it.startsWith("http") } ?: shared
            currentTab = Tab.ROUTE
            updateTabStyles()
            searchAndSelectDestination(query)
        }
    }

    private fun makeTabButton(label: String, tab: Tab): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(4), dp(8), dp(4), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            }
            setOnClickListener {
                currentTab = tab
                updateTabStyles()
                renderCurrentTab()
            }
        }
    }

    private fun updateTabStyles() {
        tabButtons.forEach { (tab, btn) ->
            val active = tab == currentTab
            btn.setTextColor(if (active) Color.parseColor("#34D399") else Color.parseColor("#94A3B8"))
            btn.background = if (active) pillBg("#132A2E", "#34D399", 12) else pillBg("#0F172A", "#1E293B", 12)
        }
    }

    private fun hasGpsPermission(): Boolean {
        val f = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val c = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return f || c
    }

    private fun loadAllData() {
        MapsNavSync.rescanNow(this)
        isLoading = true
        val gps = CopilotaCarUtils.readGps(this)
        subtitleHeader.text = if (hasGpsPermission()) {
            "GPS ${gps.updatedHHmm} · ${gps.directionLabel}"
        } else {
            "GPS non concesso (usa Genova di default)"
        }
        renderCurrentTab()

        scope.launch {
            val (activeDest, fromMaps) = CopilotaApi.resolveActiveDestination(this@MainActivity, gps)
            val radarJob = async { CopilotaApi.fetchDrivingConditions(gps.lat, gps.lng) }
            val camsJob = async { CopilotaApi.fetchRoadCams(gps, activeDest) }
            val routeJob = activeDest?.let { d -> async { CopilotaApi.fetchRouteComparison(gps.lat, gps.lng, d, fromMaps) } }

            val rRes = routeJob?.await()
            if (rRes != null) routeData = rRes

            fuelData = CopilotaApi.fetchFuel30Comparison(
                gps = gps,
                fuel = selectedFuel,
                radiusKm = 25,
                activeDest = activeDest,
                routePolyline = rRes?.bestPolyline ?: emptyList()
            )
            radarData = radarJob.await()
            camsList = camsJob.await()
            lastSyncMs = System.currentTimeMillis()
            isLoading = false
            val freshGps = CopilotaCarUtils.readGps(this@MainActivity)
            subtitleHeader.text = if (hasGpsPermission()) {
                "${freshGps.directionLabel} · Agg. ${CopilotaCarUtils.formatTime(lastSyncMs)} (GPS ${freshGps.updatedHHmm})"
            } else {
                "Agg. ${CopilotaCarUtils.formatTime(lastSyncMs)} · GPS disattivo"
            }
            renderCurrentTab()
        }
    }

    private fun renderCurrentTab() {
        contentContainer.removeAllViews()

        if (!hasGpsPermission()) {
            val gpsCard = makeCard("#1E1B4B", "#818CF8")
            gpsCard.addView(TextView(this).apply {
                text = "Permesso GPS non ancora attivo"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            gpsCard.addView(TextView(this).apply {
                text = "Concedi la posizione per avere benzinai sul tragitto, percorso A → B e radar guida precisi su smartphone e Android Auto."
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(4), 0, dp(10))
            })
            gpsCard.addView(makeActionButton("Concedi Permesso GPS", "#6366F1", Color.WHITE) {
                gpsLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            })
            contentContainer.addView(gpsCard)
        }

        if (!MapsNavSync.isListenerEnabled(this)) {
            val mapsCard = makeCard("#0F2438", "#38BDF8")
            mapsCard.addView(TextView(this).apply {
                text = "Collega destinazione Google Maps (1 tap)"
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            mapsCard.addView(TextView(this).apply {
                text = "Attiva 'Accesso alle notifiche' per Disint Copilota: leggerà in automatico la meta attiva su Google Maps per calcolare Statale Gratis e benzinai lungo il tragitto."
                textSize = 12.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(4), 0, dp(10))
            })
            mapsCard.addView(makeActionButton("Attiva lettura Google Maps", "#38BDF8", Color.parseColor("#082F49")) {
                MapsNavSync.openListenerSettings(this)
            })
            contentContainer.addView(mapsCard)
        } else {
            val activeNav = MapsNavSync.getActive(this)
            if (activeNav != null) {
                val activeCard = makeCard("#0A2622", "#34D399")
                activeCard.addView(TextView(this).apply {
                    text = "📍 Google Maps attivo: ${activeNav.destination.ifBlank { "In navigazione" }} · ${activeNav.rawSummary} (Agg. ${activeNav.updatedHHmm()})"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#A7F3D0"))
                })
                contentContainer.addView(activeCard)
            } else {
                val dbg = MapsNavSync.getDebugLog(this)
                val status = if (MapsNavSync.isListenerConnected()) "Servizio connesso" else "Servizio in riconnessione"
                val dbgCard = makeCard("#111A2C", "#334155")
                dbgCard.addView(TextView(this).apply {
                    text = "🔎 Diagnostica Maps/AA · $status"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#93C5FD"))
                })
                dbgCard.addView(TextView(this).apply {
                    text = dbg.ifBlank { "Nessuna notifica Maps/Android Auto ricevuta finora. Avvia una navigazione su Maps/AA e tocca ↻ Aggiorna." }
                    textSize = 11f
                    setTextColor(Color.parseColor("#94A3B8"))
                    setPadding(0, dp(3), 0, 0)
                })
                contentContainer.addView(dbgCard)
            }
        }

        when (currentTab) {
            Tab.FUEL -> renderFuelTab()
            Tab.ROUTE -> renderRouteTab()
            Tab.RADAR -> renderRadarTab()
            Tab.BRIEFING -> renderBriefingTab()
        }
    }

    private fun renderFuelTab() {
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        CopilotaPrefs.FUEL_TYPES.forEach { fuel ->
            val active = fuel == selectedFuel
            chipRow.addView(TextView(this).apply {
                text = fuel
                gravity = Gravity.CENTER
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (active) Color.parseColor("#052E16") else Color.parseColor("#CBD5E1"))
                background = if (active) pillBg("#34D399", "#34D399", 20) else pillBg("#1E293B", "#334155", 20)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener {
                    selectedFuel = fuel
                    CopilotaPrefs.setDefaultFuel(this@MainActivity, fuel)
                    loadAllData()
                }
            })
        }
        contentContainer.addView(chipRow)

        val d = fuelData
        if (d == null) {
            contentContainer.addView(makeLoadingCard("Scansione distributori $selectedFuel lungo il tragitto…"))
            return
        }

        val banner = makeCard("#064E3B", "#34D399")
        banner.addView(TextView(this).apply {
            text = "${d.scopeLabel} · ${d.totalZoneCount} ZONA · ${d.totalHighwayCount} AUTOSTR. · AGG. ${CopilotaCarUtils.formatTime(d.updatedAtMs)}"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#A7F3D0"))
        })
        val diff = d.diffPerLiter
        val save = d.savings50L
        banner.addView(TextView(this).apply {
            text = if (diff != null && diff > 0.01) {
                String.format(Locale.ITALY, "-%.2f €/L  (≈ %d € su 50 L)", diff, save ?: 0)
            } else {
                d.bestZone?.priceFor(selectedFuel)?.let { String.format(Locale.ITALY, "Miglior prezzo: %.3f €/L", it) } ?: "Nessun dato"
            }
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, dp(4), 0, dp(4))
        })
        d.bestHighway?.let { hwy ->
            val hp = hwy.priceFor(selectedFuel)?.let { String.format(Locale.ITALY, "%.3f €/L", it) } ?: "N/D"
            banner.addView(TextView(this).apply {
                text = "Autostrada avanti: ${hwy.brand} (${hwy.name}) a $hp (${String.format(Locale.ITALY, "%.1f", hwy.distKm)} km)"
                textSize = 12.5f
                setTextColor(Color.parseColor("#D1FAE5"))
            })
        }
        contentContainer.addView(banner)

        val sortRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        listOf(false to "€ Più economici", true to "📍 Più vicini sul tragitto").forEach { (byDist, label) ->
            val active = sortFuelByDist == byDist
            sortRow.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (active) Color.parseColor("#082F49") else Color.parseColor("#CBD5E1"))
                background = if (active) pillBg("#38BDF8", "#38BDF8", 16) else pillBg("#141C2E", "#26334D", 16)
                setPadding(dp(8), dp(7), dp(8), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener {
                    sortFuelByDist = byDist
                    renderCurrentTab()
                }
            })
        }
        contentContainer.addView(sortRow)

        val shownList = if (sortFuelByDist) {
            d.allAheadByDistance.ifEmpty { d.allZoneSorted.sortedBy { it.distKm } }
        } else {
            d.allZoneSorted
        }
        val secLabel = if (sortFuelByDist) "PROSSIMI DISTRIBUTORI SUL TRAGITTO (IN ORDINE DI KM)" else "TOP DISTRIBUTORI COMODI PER PREZZO (TOCCA PER NAVIGARE)"
        contentContainer.addView(makeSectionTitle(secLabel))
        if (shownList.isEmpty()) {
            contentContainer.addView(makeLoadingCard("Nessun distributore comodo trovato per $selectedFuel."))
        } else {
            shownList.take(8).forEachIndexed { idx, st ->
                val price = st.priceFor(selectedFuel)?.let { String.format(Locale.ITALY, "%.3f €/L", it) } ?: "N/D"
                val card = makeCard(if (idx == 0) "#0D2B24" else "#141C2E", if (idx == 0) "#34D399" else "#26334D")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val leftCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val prefix = if (idx == 0) (if (sortFuelByDist) "▶ " else "★ ") else ""
                leftCol.addView(TextView(this).apply {
                    text = "$prefix${st.brand} · ${st.city.ifBlank { st.name }}"
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.WHITE)
                })
                val routeTag = when {
                    st.isHighway -> "Autostrada · "
                    st.routeTag.isNotBlank() -> "${st.routeTag} · "
                    else -> ""
                }
                leftCol.addView(TextView(this).apply {
                    text = "${routeTag}${st.address.take(28)} · ${String.format(Locale.ITALY, "%.1f km", st.distKm)}"
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#94A3B8"))
                })
                row.addView(leftCol)
                row.addView(TextView(this).apply {
                    text = if (sortFuelByDist) String.format(Locale.ITALY, "%.1f km\n%s", st.distKm, price) else price
                    gravity = Gravity.END
                    textSize = if (sortFuelByDist) 14f else 18f
                    typeface = Typeface.MONOSPACE
                    setTextColor(if (idx == 0) Color.parseColor("#34D399") else Color.parseColor("#E2E8F0"))
                })
                card.addView(row)
                card.setOnClickListener { openPhoneMaps(st.lat, st.lng, "${st.brand} ${st.city}", false) }
                contentContainer.addView(card)
            }
        }
    }

    private fun renderRouteTab() {
        val searchCard = makeCard("#141C2E", "#3B82F6")
        searchCard.addView(TextView(this).apply {
            text = "PUNTO A (GPS LIVE) → PUNTO B (MANUALE O GOOGLE MAPS)"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#93C5FD"))
        })

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val input = EditText(this).apply {
            hint = "Es. Savona, Rapallo, Chiavari, Via Roma…"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            background = pillBg("#0A101D", "#334155", 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        val btnGo = TextView(this).apply {
            text = "Calcola"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#052E16"))
            background = pillBg("#34D399", "#34D399", 10)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { searchAndSelectDestination(input.text.toString()) }
        }
        inputRow.addView(input)
        inputRow.addView(btnGo)
        searchCard.addView(inputRow)

        searchCard.addView(TextView(this).apply {
            text = "Calcola sia Autostrada che Statale Gratis (e legge in automatico la meta attiva su Google Maps)."
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
        })
        contentContainer.addView(searchCard)

        val rc = routeData
        if (rc != null) {
            val resCard = makeCard("#111B2E", "#FBBF24")
            val src = if (rc.fromMaps) "DA GOOGLE MAPS" else "CONFRONTO LIVE"
            resCard.addView(TextView(this).apply {
                text = "$src: GPS → ${rc.dest.name.uppercase()} · AGG. ${CopilotaCarUtils.formatTime(rc.updatedAtMs)}"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FBBF24"))
            })
            val deltaTxt = rc.deltaMinutes?.let { d ->
                when {
                    d < 0 -> "Statale ${-d} min PIÙ VELOCE e senza pedaggi!"
                    d == 0 -> "Statale uguale all'autostrada e GRATIS!"
                    else -> "Statale +$d min rispetto all'autostrada"
                }
            } ?: ""
            resCard.addView(TextView(this).apply {
                text = (if (rc.recommendAlternative) "★ Consiglio: Statale Gratis" else "★ Consiglio: Autostrada") +
                    if (deltaTxt.isNotBlank()) "\n$deltaTxt" else ""
                textSize = 15.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(0, dp(4), 0, dp(10))
            })

            val cols = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            rc.highway?.let { hwy ->
                val b = makeActionButton(
                    "▶ Autostrada\n${hwy.minutes} min · ${String.format(Locale.ITALY, "%.0f", hwy.distanceKm)} km",
                    "#1E293B", Color.WHITE
                ) { openPhoneMaps(rc.dest.lat, rc.dest.lng, rc.dest.name, avoidTolls = false) }
                (b.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f; rightMargin = dp(6) }
                cols.addView(b)
            }
            rc.alternative?.let { alt ->
                val b = makeActionButton(
                    "▶ Statale Gratis\n${alt.minutes} min · ${String.format(Locale.ITALY, "%.0f", alt.distanceKm)} km",
                    "#065F46", Color.WHITE
                ) { openPhoneMaps(rc.dest.lat, rc.dest.lng, rc.dest.name, avoidTolls = true) }
                (b.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f; leftMargin = dp(6) }
                cols.addView(b)
            }
            resCard.addView(cols)
            contentContainer.addView(resCard)
        }

        contentContainer.addView(makeSectionTitle("DESTINAZIONI RECENTI / RAPIDE"))
        CopilotaPrefs.getRecents(this).forEach { dest ->
            val card = makeCard("#141C2E", "#26334D")
            card.addView(TextView(this).apply {
                text = "📍 ${dest.name}"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            card.addView(TextView(this).apply {
                text = dest.subtitle
                textSize = 12.5f
                setTextColor(Color.parseColor("#94A3B8"))
            })
            card.setOnClickListener { computeRouteFor(dest) }
            contentContainer.addView(card)
        }
    }

    private fun renderRadarTab() {
        val d = radarData
        if (d == null) {
            contentContainer.addView(makeLoadingCard("Caricamento condizioni guida e webcam…"))
            return
        }

        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        metricsRow.addView(makeMetricBox("VENTO/RAFFICHE", "${d.gustKmh} km/h",
            if (d.windAlert) "⚠ Viadotti" else "Vento ${d.windKmh}",
            if (d.windAlert) "#EF4444" else "#34D399"))
        metricsRow.addView(makeMetricBox("TEMP/ASFALTO", String.format(Locale.ITALY, "%.0f°C", d.tempC),
            if (d.iceRisk) "❄ Ghiaccio!" else "Regolare",
            "#38BDF8"))
        metricsRow.addView(makeMetricBox("VISIBILITÀ", String.format(Locale.ITALY, "%.0f km", d.visibilityKm),
            d.weatherDesc.take(12),
            "#A78BFA"))
        contentContainer.addView(metricsRow)

        val previewBox = makeCard("#0F172A", "#8B5CF6").apply { visibility = View.GONE }
        val previewTitle = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(8))
        }
        val previewImg = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(210))
        }
        previewBox.addView(previewTitle)
        previewBox.addView(previewImg)
        contentContainer.addView(previewBox)

        contentContainer.addView(makeSectionTitle("WEBCAM DAVANTI A TE · AGG. ${CopilotaCarUtils.formatTime(d.updatedAtMs)}"))
        camsList.forEach { cam ->
            val card = makeCard("#141C2E", "#26334D")
            card.addView(TextView(this).apply {
                text = "📷 ${cam.name}"
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            card.addView(TextView(this).apply {
                text = "${cam.aheadTag} · ${cam.zoneTitle}"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
            })
            card.setOnClickListener {
                previewBox.visibility = View.VISIBLE
                previewTitle.text = "● LIVE: ${cam.name} (caricamento…)"
                scope.launch {
                    val bmp = CopilotaApi.downloadBitmap(cam.url, 800, 450, cam.noRef)
                    if (bmp != null) {
                        previewImg.setImageBitmap(bmp)
                        previewTitle.text = "● LIVE: ${cam.name} · ${cam.aheadTag}"
                    } else {
                        previewTitle.text = "Snapshot non disponibile al momento"
                    }
                }
            }
            contentContainer.addView(card)
        }
    }

    private fun renderBriefingTab() {
        val card = makeCard("#0F1E36", "#38BDF8")
        card.addView(TextView(this).apply {
            text = "BRIEFING VOCALE 1-TAP"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#38BDF8"))
        })
        card.addView(TextView(this).apply {
            text = "Legge ad alta voce il miglior prezzo carburante lungo il tragitto (vs autostrada), il confronto Autostrada vs Statale Gratis e le condizioni vento/asfalto."
            textSize = 13.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(6), 0, dp(14))
        })

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val bPlay = makeActionButton("▶ Ascolta Briefing Ora", "#38BDF8", Color.parseColor("#082F49")) {
            speakBriefingNow()
        }
        (bPlay.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f; rightMargin = dp(6) }
        val bStop = makeActionButton("⏹ Ferma", "#1E293B", Color.WHITE) {
            CopilotaCarUtils.stopSpeaking()
        }
        (bStop.layoutParams as LinearLayout.LayoutParams).apply { width = ViewGroup.LayoutParams.WRAP_CONTENT; leftMargin = dp(6) }
        btnRow.addView(bPlay)
        btnRow.addView(bStop)
        card.addView(btnRow)
        contentContainer.addView(card)

        val aaCard = makeCard("#141C2E", "#26334D")
        aaCard.addView(TextView(this).apply {
            text = "Stesso APK per Smartphone & Android Auto"
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        aaCard.addView(TextView(this).apply {
            text = "Tutto ciò che imposti qui (carburante, Punto B e lettura automatica Google Maps) è sincronizzato anche sullo schermo Android Auto."
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, 0)
        })
        contentContainer.addView(aaCard)
    }

    private fun speakBriefingNow() {
        val sb = StringBuilder("Briefing Disint Copilota. ")
        fuelData?.bestZone?.let { bz ->
            val p = bz.priceFor(selectedFuel)
            sb.append("Carburanti sul tragitto: miglior $selectedFuel da ${bz.brand} a ${bz.city}, ${String.format(Locale.ITALY, "%.2f", p)} euro al litro. ")
            val save = fuelData?.savings50L
            if (save != null && save > 1) sb.append("Risparmi circa $save euro sul pieno rispetto all'autostrada. ")
        }
        routeData?.let { r ->
            val h = r.highway
            val a = r.alternative
            if (h != null && a != null) {
                sb.append("Verso ${r.dest.name}: autostrada ${h.minutes} minuti, statale gratuita ${a.minutes} minuti. ")
            } else {
                val opt = h ?: a
                sb.append("Verso ${r.dest.name}, circa ${opt?.minutes ?: 0} minuti. ")
            }
        }
        radarData?.let { rad ->
            val cond = when {
                rad.windAlert -> "Attenzione raffiche a ${rad.gustKmh} chilometri orari sui viadotti."
                rad.iceRisk -> "Attenzione rischio ghiaccio con ${rad.tempC.toInt()} gradi."
                else -> "${rad.weatherDesc}, ${rad.tempC.toInt()} gradi, vento ${rad.windKmh} chilometri orari."
            }
            sb.append("Condizioni guida: $cond")
        }
        CopilotaCarUtils.speak(this, sb.toString())
        Toast.makeText(this, "Lettura briefing avviata", Toast.LENGTH_SHORT).show()
    }

    private fun searchAndSelectDestination(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        Toast.makeText(this, "Ricerca \"$q\"…", Toast.LENGTH_SHORT).show()
        val gps = CopilotaCarUtils.readGps(this)
        scope.launch {
            val found = CopilotaApi.searchPlaces(this@MainActivity, q, gps.lat, gps.lng)
            val first = found.firstOrNull()
            if (first != null) {
                computeRouteFor(first)
            } else {
                Toast.makeText(this@MainActivity, "Destinazione non trovata", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun computeRouteFor(dest: SavedDestination) {
        CopilotaPrefs.setActiveDestination(this, dest)
        val gps = CopilotaCarUtils.readGps(this)
        Toast.makeText(this, "Calcolo Autostrada vs Statale per ${dest.name}…", Toast.LENGTH_SHORT).show()
        scope.launch {
            val rRes = CopilotaApi.fetchRouteComparison(gps.lat, gps.lng, dest, fromMaps = false)
            routeData = rRes
            fuelData = CopilotaApi.fetchFuel30Comparison(gps, selectedFuel, 25, dest, rRes.bestPolyline)
            renderCurrentTab()
        }
    }

    private fun openPhoneMaps(lat: Double, lng: Double, label: String, avoidTolls: Boolean) {
        val uri = if (avoidTolls) {
            Uri.parse("google.navigation:q=$lat,$lng&avoid=t")
        } else {
            Uri.parse("google.navigation:q=$lat,$lng")
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).apply { setPackage("com.google.android.apps.maps") }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$lat,$lng?q=$lat,$lng(${Uri.encode(label)})"))
            startActivity(fallback)
        }
    }

    private fun makeCard(bgHex: String, borderHex: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(bgHex, borderHex, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    private fun makeMetricBox(title: String, value: String, sub: String, accentHex: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg("#141C2E", accentHex, 12)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#94A3B8"))
            })
            addView(TextView(this@MainActivity).apply {
                text = value
                textSize = 19f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor(accentHex))
                setPadding(0, dp(4), 0, dp(2))
            })
            addView(TextView(this@MainActivity).apply {
                text = sub
                textSize = 11.5f
                setTextColor(Color.parseColor("#E2E8F0"))
            })
        }
    }

    private fun makeActionButton(label: String, bgHex: String, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            background = pillBg(bgHex, bgHex, 10)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { onClick() }
        }
    }

    private fun makeSectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#94A3B8"))
        setPadding(dp(2), dp(6), dp(2), dp(6))
    }

    private fun makeLoadingCard(msg: String): LinearLayout {
        val c = makeCard("#141C2E", "#26334D")
        c.addView(TextView(this).apply {
            text = msg
            textSize = 14f
            setTextColor(Color.parseColor("#CBD5E1"))
        })
        return c
    }

    private fun pillBg(bgHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
