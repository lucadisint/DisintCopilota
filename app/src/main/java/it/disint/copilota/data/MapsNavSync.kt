package it.disint.copilota.data

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TrafficLevel { GREEN, YELLOW, RED, UNKNOWN }

data class ActiveMapsNav(
    val destination: String,
    val etaMinutes: Int?,
    val distanceText: String,
    val arrivalTime: String,
    val trafficLevel: TrafficLevel,
    val rawSummary: String,
    val updatedAtMs: Long
) {
    fun isFresh(nowMs: Long = System.currentTimeMillis()): Boolean =
        (nowMs - updatedAtMs) <= 20 * 60 * 1000L

    fun updatedHHmm(): String =
        SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(updatedAtMs))
}

object MapsNavSync {
    private const val PREFS = "disint_maps_nav_sync"
    private const val KEY_JSON = "active_maps_nav"
    private const val KEY_DEBUG = "last_maps_debug"
    const val MAPS_PACKAGE = "com.google.android.apps.maps"
    const val AA_PACKAGE = "com.google.android.projection.gearhead"

    @Volatile
    private var cached: ActiveMapsNav? = null

    @Volatile
    internal var serviceRef: WeakReference<MapsNavListenerService>? = null

    @Volatile
    private var lastRebindRequestMs: Long = 0L

    fun isListenerEnabled(ctx: Context): Boolean {
        val enabled = try {
            Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
        } catch (_: Exception) {
            ""
        }
        return enabled.contains(ctx.packageName)
    }

    fun isListenerConnected(): Boolean = serviceRef?.get() != null

    /**
     * Forza una scansione immediata di tutte le notifiche attive.
     * Se Samsung/One UI ha scollegato il servizio in background, richiede subito il rebind!
     */
    fun rescanNow(ctx: Context? = null) {
        val svc = serviceRef?.get()
        if (svc != null) {
            try {
                svc.scanActiveNotifications()
            } catch (_: Exception) {}
            return
        }
        if (ctx != null && isListenerEnabled(ctx)) {
            val now = System.currentTimeMillis()
            if (now - lastRebindRequestMs > 15_000L) {
                lastRebindRequestMs = now
                try {
                    NotificationListenerService.requestRebind(
                        ComponentName(ctx.applicationContext, MapsNavListenerService::class.java)
                    )
                } catch (_: Exception) {}
            }
        }
    }

    fun openListenerSettings(ctx: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            ctx.startActivity(intent)
        } catch (_: Exception) {}
    }

    fun getDebugLog(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DEBUG, "") ?: ""

    internal fun saveDebugLog(ctx: Context, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.ITALY).format(Date())
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DEBUG, "[$ts] $msg").apply()
    }

    fun save(ctx: Context, nav: ActiveMapsNav?) {
        cached = nav
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (nav == null) {
            sp.edit().remove(KEY_JSON).apply()
            return
        }
        val j = JSONObject().apply {
            put("destination", nav.destination)
            put("etaMinutes", nav.etaMinutes ?: -1)
            put("distanceText", nav.distanceText)
            put("arrivalTime", nav.arrivalTime)
            put("trafficLevel", nav.trafficLevel.name)
            put("rawSummary", nav.rawSummary)
            put("updatedAtMs", nav.updatedAtMs)
        }
        sp.edit().putString(KEY_JSON, j.toString()).apply()
    }

    fun getActive(ctx: Context): ActiveMapsNav? {
        val mem = cached
        if (mem != null) {
            return if (mem.isFresh()) mem else null
        }
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_JSON, null)
            ?: return null
        return try {
            val j = JSONObject(raw)
            val eta = j.optInt("etaMinutes", -1).let { if (it >= 0) it else null }
            val nav = ActiveMapsNav(
                destination = j.optString("destination", ""),
                etaMinutes = eta,
                distanceText = j.optString("distanceText", ""),
                arrivalTime = j.optString("arrivalTime", ""),
                trafficLevel = runCatching {
                    TrafficLevel.valueOf(j.optString("trafficLevel", "UNKNOWN"))
                }.getOrDefault(TrafficLevel.UNKNOWN),
                rawSummary = j.optString("rawSummary", ""),
                updatedAtMs = j.optLong("updatedAtMs", 0L)
            )
            if (nav.isFresh()) {
                cached = nav
                nav
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun extractRemoteViewsTexts(ctx: Context, pkg: String, rv: RemoteViews?, errOut: MutableList<String>? = null): List<String> {
        if (rv == null) return emptyList()
        val out = mutableListOf<String>()
        val pkgCtx = try {
            ctx.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY)
        } catch (e: Exception) {
            errOut?.add("pkgCtx:${e.javaClass.simpleName}")
            ctx
        }
        val themedCtx = try {
            ContextThemeWrapper(pkgCtx, android.R.style.Theme_DeviceDefault)
        } catch (_: Exception) {
            pkgCtx
        }

        val candidates = listOf(themedCtx, pkgCtx, ctx)
        for (c in candidates) {
            try {
                val parent = FrameLayout(c)
                val view = rv.apply(c, parent)
                fun walk(v: View) {
                    if (v is TextView) {
                        val t = v.text?.toString()?.trim().orEmpty()
                        if (t.isNotBlank()) out.add(t)
                    }
                    val cd = v.contentDescription?.toString()?.trim().orEmpty()
                    if (cd.isNotBlank() && cd.length <= 120) out.add(cd)
                    if (v is ViewGroup) {
                        for (i in 0 until v.childCount) {
                            walk(v.getChildAt(i))
                        }
                    }
                }
                walk(view)
                if (out.isNotEmpty()) break
            } catch (e: Exception) {
                if (c === themedCtx) errOut?.add("rv:${e.javaClass.simpleName}")
            }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun collectBundleTexts(bundle: Bundle?, depth: Int, out: MutableList<String>, debugKeys: MutableList<String>) {
        if (bundle == null || depth > 3) return
        try {
            for (k in bundle.keySet()) {
                val v = try { bundle.get(k) } catch (_: Exception) { null } ?: continue
                when (v) {
                    is CharSequence -> {
                        val s = v.toString().trim()
                        if (s.isNotBlank()) {
                            out.add(s)
                            if (depth == 0) debugKeys.add("$k=$s")
                        }
                    }
                    is Array<*> -> {
                        for (elem in v) {
                            when (elem) {
                                is CharSequence -> {
                                    val s = elem.toString().trim()
                                    if (s.isNotBlank()) {
                                        out.add(s)
                                        if (depth == 0) debugKeys.add("$k[]=$s")
                                    }
                                }
                                is Bundle -> collectBundleTexts(elem, depth + 1, out, debugKeys)
                            }
                        }
                    }
                    is Bundle -> collectBundleTexts(v, depth + 1, out, debugKeys)
                    is Parcelable -> {
                        if (v is Bundle) collectBundleTexts(v, depth + 1, out, debugKeys)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun readShortCriticalTextSafe(n: Notification): String {
        if (Build.VERSION.SDK_INT < 35) return ""
        return try {
            val m = Notification::class.java.getMethod("getShortCriticalText")
            (m.invoke(n) as? CharSequence)?.toString()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    internal fun isRelevantNotification(sbn: StatusBarNotification): Boolean {
        val pkg = sbn.packageName
        if (pkg == MAPS_PACKAGE || pkg == AA_PACKAGE) return true
        return sbn.notification?.category == Notification.CATEGORY_NAVIGATION
    }

    internal data class ParseOutcome(
        val nav: ActiveMapsNav?,
        val debugLine: String
    )

    @Suppress("DEPRECATION")
    internal fun parseWithDebug(ctx: Context, sbn: StatusBarNotification): ParseOutcome {
        val pkg = sbn.packageName
        val shortPkg = when (pkg) {
            MAPS_PACKAGE -> "MAPS"
            AA_PACKAGE -> "AA"
            else -> pkg.substringAfterLast('.')
        }
        val n = sbn.notification ?: return ParseOutcome(null, "$shortPkg:null")
        val isOngoing = sbn.isOngoing ||
            (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
            n.category == Notification.CATEGORY_NAVIGATION

        val allRaw = mutableListOf<String>()
        val debugKv = mutableListOf<String>()
        val rvErrs = mutableListOf<String>()

        fun inspectNotification(notif: Notification, tagPrefix: String) {
            val extras = notif.extras
            if (extras != null) {
                listOf(
                    Notification.EXTRA_SUB_TEXT,
                    Notification.EXTRA_TEXT,
                    Notification.EXTRA_TITLE,
                    Notification.EXTRA_TITLE_BIG,
                    Notification.EXTRA_BIG_TEXT,
                    Notification.EXTRA_SUMMARY_TEXT,
                    Notification.EXTRA_INFO_TEXT,
                    "android.shortCriticalText"
                ).forEach { key ->
                    val v = extras.getCharSequence(key)?.toString()?.trim().orEmpty()
                    if (v.isNotBlank()) allRaw.add(v)
                }
                collectBundleTexts(extras, 0, allRaw, debugKv)
            }

            val sct = readShortCriticalTextSafe(notif)
            if (sct.isNotBlank()) {
                allRaw.add(sct)
                debugKv.add("${tagPrefix}sct=$sct")
            }

            notif.tickerText?.toString()?.trim()?.takeIf { it.isNotBlank() }?.let {
                allRaw.add(it)
                debugKv.add("${tagPrefix}ticker=$it")
            }

            notif.actions?.forEach { act ->
                val t = act.title?.toString()?.trim().orEmpty()
                if (t.isNotBlank()) debugKv.add("${tagPrefix}act=$t")
            }

            val rvTexts = mutableListOf<String>()
            rvTexts.addAll(extractRemoteViewsTexts(ctx, pkg, notif.bigContentView, rvErrs))
            rvTexts.addAll(extractRemoteViewsTexts(ctx, pkg, notif.contentView, rvErrs))
            rvTexts.addAll(extractRemoteViewsTexts(ctx, pkg, notif.headsUpContentView, rvErrs))
            if (rvTexts.isEmpty()) {
                try {
                    val pkgCtx = ctx.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY)
                    val recovered = Notification.Builder.recoverBuilder(pkgCtx, notif)
                    rvTexts.addAll(extractRemoteViewsTexts(ctx, pkg, recovered.createBigContentView(), rvErrs))
                    rvTexts.addAll(extractRemoteViewsTexts(ctx, pkg, recovered.createContentView(), rvErrs))
                    rvTexts.addAll(extractRemoteViewsTexts(ctx, pkg, recovered.createHeadsUpContentView(), rvErrs))
                } catch (_: Exception) {}
            }
            if (rvTexts.isNotEmpty()) {
                allRaw.addAll(rvTexts)
                debugKv.add("${tagPrefix}RV=${rvTexts.distinct().joinToString("|")}")
            }
        }

        inspectNotification(n, "")
        n.publicVersion?.let { inspectNotification(it, "pub:") }

        val allPieces = allRaw.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val combined = allPieces.joinToString(" · ")
        val ch = try { n.channelId ?: "-" } catch (_: Exception) { "-" }
        val errSuffix = if (rvErrs.isNotEmpty()) " err=${rvErrs.distinct().joinToString(",")}" else ""
        val summaryDbg = debugKv.distinct().take(6).joinToString(" | ").ifBlank { combined }.take(180)
        val debugLine = "$shortPkg(ch=$ch,ong=$isOngoing,cat=${n.category ?: "-"}$errSuffix): $summaryDbg"

        if (combined.isBlank()) return ParseOutcome(null, debugLine)

        val etaMinutes = extractEtaMinutes(combined)
        val distanceText = extractDistance(combined)
        val arrivalTime = extractArrivalTime(combined)
        val prev = cached?.takeIf { it.isFresh() }
        val extractedDest = extractDestination(allPieces)
        val explicitDestCue = hasExplicitDestinationCue(allPieces)

        val hasTimingOrDist = etaMinutes != null || distanceText.isNotBlank() || arrivalTime.isNotBlank()
        if (!hasTimingOrDist && !(isOngoing && explicitDestCue && extractedDest.isNotBlank())) {
            return ParseOutcome(null, debugLine)
        }
        if (!isOngoing && etaMinutes == null && distanceText.isBlank()) {
            return ParseOutcome(null, debugLine)
        }

        val destination = extractedDest.ifBlank { prev?.destination.orEmpty() }
        val trafficLevel = detectTrafficLevel(n.color, combined)

        val nav = ActiveMapsNav(
            destination = destination,
            etaMinutes = etaMinutes,
            distanceText = distanceText,
            arrivalTime = arrivalTime,
            trafficLevel = trafficLevel,
            rawSummary = listOfNotNull(
                etaMinutes?.let { formatMinutes(it) },
                distanceText.takeIf { it.isNotBlank() },
                arrivalTime.takeIf { it.isNotBlank() }?.let { "Arr. $it" }
            ).joinToString(" · ").ifBlank { if (destination.isNotBlank()) "Verso $destination" else "In navigazione" },
            updatedAtMs = System.currentTimeMillis()
        )
        return ParseOutcome(nav, debugLine)
    }

    private fun hasExplicitDestinationCue(pieces: List<String>): Boolean {
        val cue = Regex("""\b(?:verso|direzione|destinazione|navigazione\s+verso|driving\s+to|navigating\s+to|heading\s+to)\b""", RegexOption.IGNORE_CASE)
        return pieces.any { cue.containsMatchIn(it) }
    }

    internal fun parseFromNotification(ctx: Context, sbn: StatusBarNotification, recordDebug: Boolean = true): ActiveMapsNav? {
        if (!isRelevantNotification(sbn)) return null
        val outcome = parseWithDebug(ctx, sbn)
        if (recordDebug && (sbn.packageName == MAPS_PACKAGE || sbn.packageName == AA_PACKAGE)) {
            saveDebugLog(ctx, outcome.debugLine)
        }
        return outcome.nav
    }

    fun formatMinutes(totalMin: Int): String {
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h > 0 && m > 0 -> "${h}h ${m} min"
            h > 0 -> "${h}h"
            else -> "$m min"
        }
    }

    private fun extractEtaMinutes(s: String): Int? {
        val hm = Regex("""(\d{1,2})\s*(?:h|hr|or[ae])\s*(\d{1,2})\s*(?:min|mins|m\b)?""", RegexOption.IGNORE_CASE).find(s)
        if (hm != null) {
            val h = hm.groupValues[1].toIntOrNull() ?: 0
            val m = hm.groupValues[2].toIntOrNull() ?: 0
            if (h in 1..24 && m in 0..59) return h * 60 + m
        }
        val onlyH = Regex("""(\d{1,2})\s*(?:h|hr|or[ae])\b""", RegexOption.IGNORE_CASE).find(s)
        if (onlyH != null && !s.contains(":${onlyH.groupValues[1]}")) {
            val h = onlyH.groupValues[1].toIntOrNull() ?: 0
            if (h in 1..24) return h * 60
        }
        val onlyM = Regex("""(\d{1,3})\s*(?:min(?:ut[oi]|s)?|m\b|')""", RegexOption.IGNORE_CASE).find(s)
        if (onlyM != null) {
            val m = onlyM.groupValues[1].toIntOrNull()
            if (m != null && m in 0..999) return m
        }
        return null
    }

    private fun extractDistance(s: String): String {
        val km = Regex("""(\d+(?:[.,]\d+)?)\s*km\b""", RegexOption.IGNORE_CASE).find(s)
        if (km != null) return "${km.groupValues[1]} km"
        val mt = Regex("""(\d{2,4})\s*m\b""", RegexOption.IGNORE_CASE).find(s)
        if (mt != null) return "${mt.groupValues[1]} m"
        return ""
    }

    private fun extractArrivalTime(s: String): String {
        val m = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""").find(s)
        return m?.value ?: ""
    }

    private fun extractDestination(pieces: List<String>): String {
        val candidates = mutableListOf<String>()
        pieces.forEach { raw ->
            if (raw.isBlank()) return@forEach
            raw.split("·", "•", "|", "\n", " - ").forEach { part ->
                val p = part.trim()
                if (p.length >= 2) candidates.add(p)
            }
        }
        val noiseRegex = Regex(
            """^(?:\d+\s*(?:min|m|h|hr|ora|ore|km|metri).*|arrivo.*|eta.*|esci.*|svolta.*|gira.*|mantieni.*|continua.*|prosegui.*|rotonda.*|uscita.*|in\s+\d+.*|tra\s+\d+.*|\d{1,2}:\d{2}|navigazione\s+su\s+android.*|navigazione\s+in\s+corso.*|navigazione\s+attiva.*|indicazioni.*|google\s+maps|maps|android\s+auto.*|connesso.*|collegato.*|traffico.*|chiudi.*|esci\s+dalla.*|tocca\s+per.*|in\s+esecuzione.*)$""",
            RegexOption.IGNORE_CASE
        )
        for (c in candidates) {
            val cleaned = c
                .replace(Regex("""^(?:navigazione\s+verso|in\s+auto\s+verso|driving\s+to|navigating\s+to|verso|direzione|to|destinazione:?)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s*\(\d+\s*min.*\)""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleaned.length < 3) continue
            if (noiseRegex.matches(cleaned)) continue
            if (cleaned.all { it.isDigit() || it in ".,: -kmh'" }) continue
            return cleaned.take(42)
        }
        return ""
    }

    private fun detectTrafficLevel(colorInt: Int, text: String): TrafficLevel {
        val low = text.lowercase(Locale.ITALY)
        if (low.contains("intenso") || low.contains("coda") || low.contains("blocc") ||
            low.contains("heavy") || low.contains("chius") || low.contains("incidente")
        ) {
            return TrafficLevel.RED
        }
        if (low.contains("rallent") || low.contains("ritard") || low.contains("moderat") ||
            low.contains("più lento") || low.contains("delay") || low.contains("slower")
        ) {
            return TrafficLevel.YELLOW
        }
        if (low.contains("scorrevole") || low.contains("normale") || low.contains("più veloce") ||
            low.contains("usual") || low.contains("fast")
        ) {
            return TrafficLevel.GREEN
        }
        if (colorInt != 0) {
            val r = Color.red(colorInt)
            val g = Color.green(colorInt)
            val b = Color.blue(colorInt)
            if (r > 180 && g < 110 && b < 110) return TrafficLevel.RED
            if (r > 180 && g in 110..210 && b < 100) return TrafficLevel.YELLOW
            if (g > 130 && g > r + 20) return TrafficLevel.GREEN
        }
        return TrafficLevel.GREEN
    }
}

class MapsNavListenerService : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        MapsNavSync.serviceRef = WeakReference(this)
        scanActiveNotifications()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (MapsNavSync.serviceRef?.get() === this) {
            MapsNavSync.serviceRef = null
        }
    }

    internal fun scanActiveNotifications() {
        try {
            val active = activeNotifications ?: return
            val relevant = active.filter { MapsNavSync.isRelevantNotification(it) }.sortedBy {
                when (it.packageName) {
                    MapsNavSync.MAPS_PACKAGE -> 0
                    MapsNavSync.AA_PACKAGE -> 1
                    else -> 2
                }
            }
            if (relevant.isEmpty()) {
                MapsNavSync.saveDebugLog(applicationContext, "Nessuna notifica Maps/AA attiva tra ${active.size} notifiche")
                return
            }
            val dbgLines = mutableListOf<String>()
            var bestNav: ActiveMapsNav? = null
            for (sbn in relevant) {
                val res = MapsNavSync.parseWithDebug(applicationContext, sbn)
                dbgLines.add(res.debugLine)
                if (res.nav != null) {
                    if (bestNav == null ||
                        (bestNav.etaMinutes == null && res.nav.etaMinutes != null) ||
                        (bestNav.destination.isBlank() && res.nav.destination.isNotBlank())
                    ) {
                        bestNav = res.nav
                    }
                }
            }
            MapsNavSync.saveDebugLog(applicationContext, dbgLines.joinToString("\n").take(420))
            if (bestNav != null) {
                MapsNavSync.save(applicationContext, bestNav)
            }
        } catch (_: Exception) {}
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || !MapsNavSync.isRelevantNotification(sbn)) return
        MapsNavSync.serviceRef = WeakReference(this)
        val parsed = MapsNavSync.parseFromNotification(applicationContext, sbn, recordDebug = true)
        if (parsed != null) {
            MapsNavSync.save(applicationContext, parsed)
        } else {
            scanActiveNotifications()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MapsNavSync.MAPS_PACKAGE) return
        try {
            val stillNav = activeNotifications?.any {
                MapsNavSync.isRelevantNotification(it) &&
                    MapsNavSync.parseFromNotification(applicationContext, it, recordDebug = false) != null
            } ?: false
            if (!stillNav) {
                val cur = MapsNavSync.getActive(applicationContext)
                if (cur != null && (System.currentTimeMillis() - cur.updatedAtMs) > 90_000L) {
                    MapsNavSync.save(applicationContext, null)
                }
            }
        } catch (_: Exception) {}
    }
}
