package it.disint.copilota.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedDestination(
    val name: String,
    val subtitle: String,
    val lat: Double,
    val lng: Double
)

object CopilotaPrefs {
    private const val PREFS = "disint_copilota_prefs"
    private const val KEY_FUEL = "default_fuel"
    private const val KEY_ACTIVE_DEST = "active_dest_json"
    private const val KEY_RECENTS = "recent_dests_json"

    val FUEL_TYPES = listOf("Benzina", "Gasolio", "GPL", "Metano")

    fun getDefaultFuel(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_FUEL, "Benzina") ?: "Benzina"

    fun setDefaultFuel(ctx: Context, fuel: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_FUEL, fuel).apply()
    }

    fun getActiveDestination(ctx: Context): SavedDestination? {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_DEST, null) ?: return null
        return try {
            val j = JSONObject(raw)
            SavedDestination(
                name = j.optString("name"),
                subtitle = j.optString("subtitle"),
                lat = j.optDouble("lat"),
                lng = j.optDouble("lng")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun setActiveDestination(ctx: Context, dest: SavedDestination) {
        val j = JSONObject().apply {
            put("name", dest.name)
            put("subtitle", dest.subtitle)
            put("lat", dest.lat)
            put("lng", dest.lng)
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE_DEST, j.toString()).apply()
        addRecent(ctx, dest)
    }

    fun getRecents(ctx: Context): List<SavedDestination> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_RECENTS, null) ?: return defaultSuggestions()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<SavedDestination>()
            for (i in 0 until arr.length()) {
                val j = arr.getJSONObject(i)
                out.add(
                    SavedDestination(
                        name = j.optString("name"),
                        subtitle = j.optString("subtitle"),
                        lat = j.optDouble("lat"),
                        lng = j.optDouble("lng")
                    )
                )
            }
            if (out.isEmpty()) defaultSuggestions() else out
        } catch (_: Exception) {
            defaultSuggestions()
        }
    }

    fun addRecent(ctx: Context, dest: SavedDestination) {
        val current = getRecents(ctx).filterNot { it.name.equals(dest.name, ignoreCase = true) }
        val updated = (listOf(dest) + current).take(6)
        val arr = JSONArray()
        updated.forEach {
            arr.put(JSONObject().apply {
                put("name", it.name)
                put("subtitle", it.subtitle)
                put("lat", it.lat)
                put("lng", it.lng)
            })
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_RECENTS, arr.toString()).apply()
    }

    private fun defaultSuggestions(): List<SavedDestination> = listOf(
        SavedDestination("Savona", "Liguria · Ponente", 44.3091, 8.4772),
        SavedDestination("Rapallo", "Liguria · Levante", 44.3502, 9.2305),
        SavedDestination("Serravalle Scrivia", "Piemonte · A7 / Giovi", 44.7228, 8.8576),
        SavedDestination("Aeroporto Genova", "Cristoforo Colombo", 44.4133, 8.8375)
    )
}
