package it.disint.copilota.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.*
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import it.disint.copilota.data.CamItem
import it.disint.copilota.data.CopilotaApi
import kotlinx.coroutines.*

class RadarScreen(carContext: CarContext) : Screen(carContext) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var cams: List<CamItem> = emptyList()
    private var loading: Boolean = true
    private var lastUpdatedMs: Long = 0L

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) { scope.cancel() }
        })
        loadRadar()
    }

    private fun loadRadar() {
        loading = true
        val gps = CopilotaCarUtils.readGps(carContext)
        CopilotaSurfaceRenderer.directionLabel = gps.directionLabel
        CopilotaSurfaceRenderer.speedKmh = gps.speedKmh
        CopilotaSurfaceRenderer.gpsUpdatedHHmm = gps.updatedHHmm
        CopilotaSurfaceRenderer.mode = SurfaceMode.RADAR
        CopilotaSurfaceRenderer.render()
        invalidate()

        scope.launch {
            val (activeDest, _) = CopilotaApi.resolveActiveDestination(carContext, gps)
            val condJob = async { CopilotaApi.fetchDrivingConditions(gps.lat, gps.lng) }
            val camJob = async { CopilotaApi.fetchRoadCams(gps, activeDest) }
            CopilotaSurfaceRenderer.radarData = condJob.await()
            cams = camJob.await()
            lastUpdatedMs = System.currentTimeMillis()
            loading = false
            CopilotaSurfaceRenderer.mode = SurfaceMode.RADAR
            CopilotaSurfaceRenderer.render()
            invalidate()
        }
    }

    private fun showCamLive(cam: CamItem) {
        scope.launch {
            val bmp = CopilotaApi.downloadBitmap(cam.url, 640, 360, cam.noRef)
            if (bmp != null) {
                CopilotaSurfaceRenderer.previewBitmap?.recycle()
                CopilotaSurfaceRenderer.previewBitmap = bmp
                CopilotaSurfaceRenderer.previewTitle = "${cam.name} · ${cam.aheadTag}"
                CopilotaSurfaceRenderer.mode = SurfaceMode.WEBCAM_PREVIEW
                CopilotaSurfaceRenderer.render()
            }
        }
    }

    override fun onGetTemplate(): Template {
        val listBuilder = ItemList.Builder()
        if (loading) {
            listBuilder.addItem(
                Row.Builder()
                    .setTitle("Caricamento Radar Guida…")
                    .addText("Posizione GPS reale e webcam davanti a te")
                    .build()
            )
        } else {
            val d = CopilotaSurfaceRenderer.radarData
            listBuilder.addItem(
                Row.Builder()
                    .setTitle(
                        when {
                            d?.windAlert == true -> "⚠ Raffiche ${d.gustKmh} km/h sui viadotti"
                            d?.iceRisk == true -> "❄ Rischio ghiaccio (${d.tempC.toInt()}°C)"
                            else -> "Condizioni OK · ${d?.tempC?.toInt() ?: 0}°C · Vento ${d?.windKmh ?: 0} km/h"
                        }
                    )
                    .addText("${d?.weatherDesc ?: ""} · ${CopilotaSurfaceRenderer.directionLabel} · Vista Radar")
                    .setOnClickListener {
                        CopilotaSurfaceRenderer.mode = SurfaceMode.RADAR
                        CopilotaSurfaceRenderer.render()
                    }
                    .build()
            )

            cams.take(5).forEach { cam ->
                listBuilder.addItem(
                    Row.Builder()
                        .setTitle("📷 ${cam.name}")
                        .addText("${cam.aheadTag} · ${cam.zoneTitle}")
                        .setOnClickListener { showCamLive(cam) }
                        .build()
                )
            }
        }

        val upd = if (lastUpdatedMs > 0L) " · Agg. ${CopilotaCarUtils.formatTime(lastUpdatedMs)}" else ""
        val listTemplate = ListTemplate.Builder()
            .setTitle("Radar & Cam$upd")
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle("Aggiorna")
                    .setOnClickListener { loadRadar() }
                    .build()
            )
            .build()

        return MapWithContentTemplate.Builder()
            .setContentTemplate(listTemplate)
            .setActionStrip(actionStrip)
            .build()
    }
}
