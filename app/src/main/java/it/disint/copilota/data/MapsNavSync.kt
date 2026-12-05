package it.disint.copilota.data

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import org.json.JSONObject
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
    const val MAPS_PACKAGE = "com.google.android.apps.maps"
    const val AA_PACKAGE = "com.google.android.projection.gearhead"

    @Volatile
    private var cached: ActiveMapsNav? = null

    fun isListenerEnabled(ctx: Context): Boolean {
        val enabled = try {
            Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
        } catch (_: Exception) {
            ""
        }
        return enabled.contains(ctx.packageName)
    }

    fun openListenerSettings(ctx: Context) {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            ctx.startActivity(intent)
        } catch (_: Exception) {}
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
    private fun extractRemoteViewsTexts(ctx: Context, rv: RemoteViews?): List<String> {
        if (rv == null) return emptyList()
        val out = mutableListOf<String>()
        try {
            val parent = FrameLayout(ctx)
            val view = rv.apply(ctx, parent)
            fun walk(v: View) {
                if (v is TextView) {
                    val t = v.text?.toString()?.trim().orEmpty()
                    if (t.isNotBlank()) out.add(t)
                } else if (v is ViewGroup) {
                    for (i in 0 until v.childCount) {
                        walk(v.getChildAt(i))
                    }
                }
            }
            walk(view)
        } catch (_: Exception) {}
        return out
    }

    @Suppress("DEPRECATION")
    internal fun parseFromNotification(ctx: Context, sbn: StatusBarNotification): ActiveMapsNav? {
        val pkg = sbn.packageName
        if (pkg != MAPS_PACKAGE && pkg != AA_PACKAGE) return null
        val n = sbn.notification ?: return null
        val extras = n.extras ?: return null

        val isOngoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
            n.category == Notification.CATEGORY_NAVIGATION

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val titleBig = extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val info = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()?.trim().orEmpty()
        val summary = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString()?.trim().orEmpty()
        val ticker = n.tickerText?.toString()?.trim().orEmpty()
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotBlank() } }
            .orEmpty()

        val rvTexts = buildList {
            addAll(extractRemoteViewsTexts(ctx, n.bigContentView))
            addAll(extractRemoteViewsTexts(ctx, n.contentView))
        }.distinct()

        val allPieces = (listOf(sub, text, title, titleBig, big, summary, info, ticker) + textLines + rvTexts)
            .filter { it.isNotBlank() }
            .distinct()
        val combined = allPieces.joinToString(" · ")
        if (combined.isBlank()) return null

        val etaMinutes = extractEtaMinutes(combined)
        val distanceText = extractDistance(combined)
        val arrivalTime = extractArrivalTime(combined)

        if (!isOngoing && etaMinutes == null && distanceText.isBlank()) return null
        if (etaMinutes == null && distanceText.isBlank() && arrivalTime.isBlank()) return null

        val prev = cached?.takeIf { it.isFresh() }
        val destination = extractDestination(allPieces).ifBlank { prev?.destination.orEmpty() }
        val trafficLevel = detectTrafficLevel(n.color, combined)

        return ActiveMapsNav(
            destination = destination,
            etaMinutes = etaMinutes,
            distanceText = distanceText,
            arrivalTime = arrivalTime,
            trafficLevel = trafficLevel,
            rawSummary = listOfNotNull(
                etaMinutes?.let { formatMinutes(it) },
                distanceText.takeIf { it.isNotBlank() },
                arrivalTime.takeIf { it.isNotBlank() }?.let { "Arr. $it" }
            ).joinToString(" · "),
            updatedAtMs = System.currentTimeMillis()
        )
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
        val hm = Regex("""(\d{1,2})\s*(?:h|or[ae])\s*(\d{1,2})\s*(?:min|m\b)""", RegexOption.IGNORE_CASE).find(s)
        if (hm != null) {
            val h = hm.groupValues[1].toIntOrNull() ?: 0
            val m = hm.groupValues[2].toIntOrNull() ?: 0
            return h * 60 + m
        }
        val onlyH = Regex("""(\d{1,2})\s*(?:h|or[ae])\b""", RegexOption.IGNORE_CASE).find(s)
        if (onlyH != null && !s.contains(":${onlyH.groupValues[1]}")) {
            val h = onlyH.groupValues[1].toIntOrNull() ?: 0
            if (h in 1..24) return h * 60
        }
        val onlyM = Regex("""(\d{1,3})\s*(?:min(?:ut[oi])?|m\b)""", RegexOption.IGNORE_CASE).find(s)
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
            """^(?:\d+\s*(?:min|m|h|ora|ore|km|metri).*|arrivo.*|eta.*|esci.*|svolta.*|gira.*|mantieni.*|continua.*|prosegui.*|rotonda.*|uscita.*|in\s+\d+.*|tra\s+\d+.*|\d{1,2}:\d{2}|navigazione.*|indicazioni.*|google\s+maps|android\s+auto|traffico.*|chiudi.*|esci\s+dalla.*)$""",
            RegexOption.IGNORE_CASE
        )
        for (c in candidates) {
            val cleaned = c
                .replace(Regex("""^(?:verso|direzione|to|destinazione:?)\s+""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s*\(\d+\s*min.*\)""", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleaned.length < 3) continue
            if (noiseRegex.matches(cleaned)) continue
            if (cleaned.all { it.isDigit() || it in ".,: -kmh" }) continue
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
        try {
            val active = activeNotifications ?: return
            for (sbn in active) {
                if (sbn.packageName == MapsNavSync.MAPS_PACKAGE || sbn.packageName == MapsNavSync.AA_PACKAGE) {
                    MapsNavSync.parseFromNotification(applicationContext, sbn)?.let {
                        MapsNavSync.save(applicationContext, it)
                        return
                    }
                }
            }
        } catch (_: Exception) {}
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName != MapsNavSync.MAPS_PACKAGE && sbn.packageName != MapsNavSync.AA_PACKAGE) return
        val parsed = MapsNavSync.parseFromNotification(applicationContext, sbn)
        if (parsed != null) {
            MapsNavSync.save(applicationContext, parsed)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MapsNavSync.MAPS_PACKAGE) return
        try {
            val stillNav = activeNotifications?.any {
                (it.packageName == MapsNavSync.MAPS_PACKAGE || it.packageName == MapsNavSync.AA_PACKAGE) &&
                    MapsNavSync.parseFromNotification(applicationContext, it) != null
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
