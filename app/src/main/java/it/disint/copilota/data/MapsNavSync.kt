package it.disint.copilota.data

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs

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

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    private var cached: ActiveMapsNav? = null

    @Volatile
    internal var serviceRef: WeakReference<MapsNavListenerService>? = null

    @Volatile
    private var lastRebindRequestMs: Long = 0L

    fun addListener(cb: () -> Unit) { listeners.add(cb) }
    fun removeListener(cb: () -> Unit) { listeners.remove(cb) }

    private fun notifyListeners() {
        mainHandler.post {
            listeners.forEach { cb ->
                try { cb() } catch (_: Exception) {}
            }
        }
    }

    fun isListenerEnabled(ctx: Context): Boolean {
        val enabled = try {
            Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
        } catch (_: Exception) {
            ""
        }
        return enabled.contains(ctx.packageName)
    }

    fun isListenerConnected(): Boolean = serviceRef?.get() != null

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
            if (now - lastRebindRequestMs > 12_000L) {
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
        val prev = cached
        cached = nav
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (nav == null) {
            sp.edit().remove(KEY_JSON).apply()
            if (prev != null) notifyListeners()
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
        notifyListeners()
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

    private val TECH_KEYS = setOf(
        "android.template", "android.appInfo", "android.substName",
        "android.reduced.images", "android.showChronometer",
        "android.chronometerCountDown", "android.showWhen",
        "android.remoteInputHistory", "android.people.list"
    )

    private val PACKAGE_LIKE_REGEX = Regex("""^(?:com|org|net|it|io|android|androidx)\.[a-zA-Z0-9_$.]+$""")

    private fun isTechnicalString(s: String): Boolean {
        val t = s.trim()
        if (t.isBlank()) return true
        if (PACKAGE_LIKE_REGEX.matches(t)) return true
        if (t.contains("com.google.") || t.contains("android.app.") || t.contains("androidx.")) return true
        return false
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
                        if (t.isNotBlank() && !isTechnicalString(t)) out.add(t)
                    }
                    val cd = v.contentDescription?.toString()?.trim().orEmpty()
                    if (cd.isNotBlank() && cd.length <= 120 && !isTechnicalString(cd)) out.add(cd)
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
                if (k in TECH_KEYS) continue
                val v = try { bundle.get(k) } catch (_: Exception) { null } ?: continue
                when (v) {
                    is CharSequence -> {
                        val s = v.toString().trim()
                        if (s.isNotBlank() && !isTechnicalString(s)) {
                            out.add(s)
                            if (depth == 0) debugKeys.add("$k=$s")
                        }
                    }
                    is Array<*> -> {
                        for (elem in v) {
                            when (elem) {
                                is CharSequence -> {
                                    val s = elem.toString().trim()
                                    if (s.isNotBlank() && !isTechnicalString(s)) {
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

    private fun isTripSummaryPiece(s: String): Boolean {
        val hasEta = Regex("""\b\d+\s*(?:min|mins|minuti|h|hr|ora|ore)\b""", RegexOption.IGNORE_CASE).containsMatchIn(s)
        val hasArrival = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""").containsMatchIn(s) ||
            s.contains("arrivo", ignoreCase = true) || s.contains("eta", ignoreCase = true)
        return hasEta || hasArrival
    }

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

        val summaryPieces = mutableListOf<String>()
        val allRaw = mutableListOf<String>()
        val debugKv = mutableListOf<String>()
        val rvErrs = mutableListOf<String>()

        fun inspectNotification(notif: Notification, tagPrefix: String) {
            val extras = notif.extras
            if (extras != null) {
                val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
                if (subText.isNotBlank() && !isTechnicalString(subText)) {
                    summaryPieces.add(subText)
                    allRaw.add(subText)
                }
                val summaryText = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString()?.trim().orEmpty()
                if (summaryText.isNotBlank() && !isTechnicalString(summaryText)) {
                    summaryPieces.add(summaryText)
                    allRaw.add(summaryText)
                }
                val infoText = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()?.trim().orEmpty()
                if (infoText.isNotBlank() && !isTechnicalString(infoText)) {
                    if (isTripSummaryPiece(infoText)) summaryPieces.add(infoText)
                    allRaw.add(infoText)
                }
                val sctExtra = extras.getCharSequence("android.shortCriticalText")?.toString()?.trim().orEmpty()
                if (sctExtra.isNotBlank() && !isTechnicalString(sctExtra)) {
                    if (isTripSummaryPiece(sctExtra)) summaryPieces.add(sctExtra)
                    allRaw.add(sctExtra)
                }
                listOf(
                    Notification.EXTRA_TEXT,
                    Notification.EXTRA_TITLE,
                    Notification.EXTRA_TITLE_BIG,
                    Notification.EXTRA_BIG_TEXT
                ).forEach { key ->
                    val v = extras.getCharSequence(key)?.toString()?.trim().orEmpty()
                    if (v.isNotBlank() && !isTechnicalString(v)) {
                        if (isTripSummaryPiece(v)) summaryPieces.add(v)
                        allRaw.add(v)
                    }
                }
                collectBundleTexts(extras, 0, allRaw, debugKv)
            }

            val sct = readShortCriticalTextSafe(notif)
            if (sct.isNotBlank() && !isTechnicalString(sct)) {
                if (isTripSummaryPiece(sct)) summaryPieces.add(sct)
                allRaw.add(sct)
                debugKv.add("${tagPrefix}sct=$sct")
            }

            notif.tickerText?.toString()?.trim()?.takeIf { it.isNotBlank() && !isTechnicalString(it) }?.let {
                if (isTripSummaryPiece(it)) summaryPieces.add(it)
                allRaw.add(it)
                debugKv.add("${tagPrefix}ticker=$it")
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
                rvTexts.forEach { t ->
                    if (isTripSummaryPiece(t)) summaryPieces.add(t)
                    allRaw.add(t)
                }
                debugKv.add("${tagPrefix}RV=${rvTexts.distinct().joinToString("|")}")
            }
        }

        inspectNotification(n, "")
        n.publicVersion?.let { inspectNotification(it, "pub:") }

        val cleanSummary = summaryPieces.map { it.trim() }.filter { it.isNotBlank() && !isTechnicalString(it) }.distinct()
        val allPieces = allRaw.map { it.trim() }.filter { it.isNotBlank() && !isTechnicalString(it) }.distinct()
        val summaryCombined = cleanSummary.joinToString(" · ")
        val combined = allPieces.joinToString(" · ")
        val ch = try { n.channelId ?: "-" } catch (_: Exception) { "-" }
        val errSuffix = if (rvErrs.isNotEmpty()) " err=${rvErrs.distinct().joinToString(",")}" else ""
        val summaryDbg = debugKv.distinct().take(6).joinToString(" | ").ifBlank { combined }.take(200)
        val debugLine = "$shortPkg(ch=$ch,ong=$isOngoing,cat=${n.category ?: "-"}$errSuffix): $summaryDbg"

        if (combined.isBlank()) return ParseOutcome(null, debugLine)

        val arrivalTime = extractArrivalTime(summaryCombined).ifBlank { extractArrivalTime(combined) }
        val etaFromArrival = computeEtaFromArrival(arrivalTime)
        val rawEta = extractEtaMinutes(summaryCombined) ?: extractEtaMinutes(combined)
        val etaMinutes = when {
            rawEta != null && etaFromArrival != null && abs(rawEta - etaFromArrival) > 45 -> etaFromArrival
            rawEta != null -> rawEta
            else -> etaFromArrival
        }

        val distanceText = extractLargestDistance(cleanSummary).ifBlank { extractLargestDistance(allPieces) }

        val hasTimingOrDist = etaMinutes != null || distanceText.isNotBlank() || arrivalTime.isNotBlank()
        if (!hasTimingOrDist) return ParseOutcome(null, debugLine)
        if (!isOngoing && etaMinutes == null && arrivalTime.isBlank()) return ParseOutcome(null, debugLine)

        val prev = cached?.takeIf { it.isFresh() }
        val extractedDest = extractFinalDestination(cleanSummary, allPieces)
        val destination = extractedDest.ifBlank { prev?.destination.orEmpty() }
        val trafficLevel = detectTrafficLevel(n.color, "$summaryCombined $combined")

        val nav = ActiveMapsNav(
            destination = destination,
            etaMinutes = etaMinutes,
            distanceText = distanceText,
            arrivalTime = arrivalTime,
            trafficLevel = trafficLevel,
            rawSummary = listOfNotNull(
                distanceText.takeIf { it.isNotBlank() },
                etaMinutes?.let { formatMinutes(it) },
                arrivalTime.takeIf { it.isNotBlank() }?.let { "Arr. $it" }
            ).joinToString(" · ").ifBlank { "Navigazione attiva" },
            updatedAtMs = System.currentTimeMillis()
        )
        return ParseOutcome(nav, debugLine)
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

    private fun computeEtaFromArrival(hhmm: String): Int? {
        val parts = hhmm.split(":")
        if (parts.size != 2) return null
        val ah = parts[0].toIntOrNull() ?: return null
        val am = parts[1].toIntOrNull() ?: return null
        if (ah !in 0..23 || am !in 0..59) return null
        val cal = Calendar.getInstance()
        val nowTotal = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val arrTotal = ah * 60 + am
        var diff = arrTotal - nowTotal
        if (diff < -10) diff += 1440
        if (diff < 0) diff = 0
        return if (diff in 0..720) diff else null
    }

    private fun extractEtaMinutes(s: String): Int? {
        if (s.isBlank()) return null
        val hm = Regex("""(\d{1,2})\s*(?:h|hr|or[ae])\s*(\d{1,2})\s*(?:min(?:ut[oi]|s)?)?\b""", RegexOption.IGNORE_CASE).find(s)
        if (hm != null) {
            val h = hm.groupValues[1].toIntOrNull() ?: 0
            val m = hm.groupValues[2].toIntOrNull() ?: 0
            if (h in 1..18 && m in 0..59) return h * 60 + m
        }
        val onlyH = Regex("""(\d{1,2})\s*(?:h|hr|or[ae])\b""", RegexOption.IGNORE_CASE).find(s)
        if (onlyH != null && !s.contains(":${onlyH.groupValues[1]}")) {
            val h = onlyH.groupValues[1].toIntOrNull() ?: 0
            if (h in 1..18) return h * 60
        }
        val onlyM = Regex("""(\d{1,3})\s*(?:min(?:ut[oi]|s)?)\b""", RegexOption.IGNORE_CASE).find(s)
        if (onlyM != null) {
            val m = onlyM.groupValues[1].toIntOrNull()
            if (m != null && m in 0..600) return m
        }
        return null
    }

    private fun extractLargestDistance(pieces: List<String>): String {
        var bestMeters = -1.0
        var bestFormatted = ""
        val kmRegex = Regex("""(\d+(?:[.,]\d+)?)\s*km\b""", RegexOption.IGNORE_CASE)
        val mRegex = Regex("""(\d{2,4})\s*m\b""", RegexOption.IGNORE_CASE)

        for (p in pieces) {
            for (m in kmRegex.findAll(p)) {
                val rawNum = m.groupValues[1]
                val kmVal = rawNum.replace(',', '.').toDoubleOrNull() ?: continue
                val meters = kmVal * 1000.0
                if (meters > bestMeters && kmVal <= 3000.0) {
                    bestMeters = meters
                    bestFormatted = "$rawNum km"
                }
            }
            for (m in mRegex.findAll(p)) {
                val rawNum = m.groupValues[1]
                val meters = rawNum.toDoubleOrNull() ?: continue
                if (meters > bestMeters && meters < 10000.0) {
                    bestMeters = meters
                    bestFormatted = "$rawNum m"
                }
            }
        }
        return bestFormatted
    }

    private fun extractArrivalTime(s: String): String {
        val m = Regex("""\b([01]?\d|2[0-3]):([0-5]\d)\b""").find(s)
        return m?.value ?: ""
    }

    private fun extractFinalDestination(summaryPieces: List<String>, allPieces: List<String>): String {
        val explicitRegex = Regex(
            """(?:navigazione\s+verso|in\s+auto\s+verso|destinazione:?|arrivo\s+a|driving\s+to|navigating\s+to)\s+([^·•|\n]+)""",
            RegexOption.IGNORE_CASE
        )
        for (p in allPieces) {
            val m = explicitRegex.find(p)
            if (m != null) {
                val cleaned = cleanDestCandidate(m.groupValues[1])
                if (cleaned.isNotBlank()) return cleaned
            }
        }

        for (raw in summaryPieces) {
            raw.split("·", "•", "|", "\n", " - ").forEach { part ->
                val cleaned = cleanDestCandidate(part)
                if (cleaned.isNotBlank()) return cleaned
            }
        }
        return ""
    }

    private fun cleanDestCandidate(raw: String): String {
        val cleaned = raw
            .replace(Regex("""^(?:navigazione\s+verso|verso|direzione|to|destinazione:?)\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\(\d+\s*min.*\)""", RegexOption.IGNORE_CASE), "")
            .trim()
        if (cleaned.length < 3 || isTechnicalString(cleaned)) return ""

        val rejectRegex = Regex(
            """^(?:\d+(?:[.,]\d+)?\s*(?:min(?:ut[oi]|s)?|m|mt|h|hr|or[ae]|km|mi|metri).*|arrivo.*|arr\..*|eta.*|\d{1,2}:\d{2}|via\s+.*|viale\s+.*|corso\s+.*|piazza\s+.*|piazzale\s+.*|largo\s+.*|vicolo\s+.*|strada\s+.*|lungomare\s+.*|calata\s+.*|salita\s+.*|passo\s+.*|ss\s*\d+.*|sp\s*\d+.*|sr\s*\d+.*|a\d{1,2}\b.*|esci.*|svolta.*|gira.*|mantieni.*|continua.*|prosegui.*|prendi.*|imbocca.*|tieni.*|rotonda.*|rotatoria.*|svincolo.*|uscita.*|in\s+\d+.*|tra\s+\d+.*|dopo\s+\d+.*|navigazione.*|indicazioni.*|google\s+maps|maps|android\s+auto.*|connesso.*|collegato.*|traffico.*|chiudi.*|tocca\s+per.*|in\s+esecuzione.*|in\s+corso.*)$""",
            RegexOption.IGNORE_CASE
        )
        if (rejectRegex.matches(cleaned)) return ""
        if (cleaned.all { it.isDigit() || it in ".,: -kmh'" }) return ""
        return cleaned.take(36)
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
                        (bestNav.distanceText.isBlank() && res.nav.distanceText.isNotBlank()) ||
                        (bestNav.etaMinutes == null && res.nav.etaMinutes != null)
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
