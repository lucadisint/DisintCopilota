package it.disint.copilota

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import it.disint.copilota.car.CopilotaCarUtils
import it.disint.copilota.data.CopilotaApi
import it.disint.copilota.data.CopilotaPrefs
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var statusView: TextView
    private lateinit var destInput: EditText

    private val gpsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0A1224"))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 72, 48, 48)
        }

        val title = TextView(this).apply {
            text = "Disint Copilota"
            textSize = 26f
            setTextColor(Color.WHITE)
        }
        val sub = TextView(this).apply {
            text = "Companion Android Auto · Carburanti 30 km, Percorso A→B, Radar Guida"
            textSize = 14f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 8, 0, 28)
        }

        statusView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#34D399"))
            setPadding(0, 0, 0, 24)
        }

        val btnGps = Button(this).apply {
            text = "Concedi permesso GPS"
            setOnClickListener {
                gpsLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        }

        val fuelLabel = TextView(this).apply {
            text = "Carburante predefinito (raggio 30 km):"
            textSize = 15f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 32, 0, 8)
        }

        val spinner = Spinner(this).apply {
            val fuels = CopilotaPrefs.FUEL_TYPES
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, fuels)
            setSelection(fuels.indexOf(CopilotaPrefs.getDefaultFuel(this@MainActivity)).coerceAtLeast(0))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, pos: Int, id: Long) {
                    CopilotaPrefs.setDefaultFuel(this@MainActivity, fuels[pos])
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        val destLabel = TextView(this).apply {
            text = "Imposta Punto B rapido (oppure Condividi da Google Maps → Disint Copilota):"
            textSize = 15f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 32, 0, 8)
        }

        destInput = EditText(this).apply {
            hint = "Es. Savona, Rapallo, Aeroporto Genova…"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
        }

        val btnSaveDest = Button(this).apply {
            text = "Imposta Punto B per Android Auto"
            setOnClickListener { resolveAndSaveDest(destInput.text.toString()) }
        }

        val note = TextView(this).apply {
            text = "\nCollega il telefono all'auto: Disint Copilota apparirà tra le app Android Auto (Origini sconosciute attive)."
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.START
        }

        box.addView(title)
        box.addView(sub)
        box.addView(statusView)
        box.addView(btnGps)
        box.addView(fuelLabel)
        box.addView(spinner)
        box.addView(destLabel)
        box.addView(destInput)
        box.addView(btnSaveDest)
        box.addView(note)
        root.addView(box)
        setContentView(root)

        handleSharedIntent(intent)
        updateStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSharedIntent(intent)
    }

    private fun handleSharedIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            // Estrae la prima riga leggibile (Google Maps condivide "Nome luogo\nhttps://maps.app.goo.gl/...")
            val query = shared.lines().firstOrNull { it.isNotBlank() && !it.startsWith("http") } ?: shared
            destInput.setText(query)
            resolveAndSaveDest(query)
        }
    }

    private fun resolveAndSaveDest(query: String) {
        val q = query.trim()
        if (q.length < 2) return
        statusView.text = "Ricerca destinazione \"$q\"…"
        val gps = CopilotaCarUtils.readGps(this)
        scope.launch {
            val found = CopilotaApi.searchPlaces(q, gps.lat, gps.lng)
            val first = found.firstOrNull()
            if (first != null) {
                CopilotaPrefs.setActiveDestination(this@MainActivity, first)
                Toast.makeText(this@MainActivity, "Punto B pronto in plancia: ${first.name}", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@MainActivity, "Destinazione non trovata", Toast.LENGTH_SHORT).show()
            }
            updateStatus()
        }
    }

    private fun updateStatus() {
        val hasGps = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val dest = CopilotaPrefs.getActiveDestination(this)?.name ?: "Non impostata (scegli in auto)"
        statusView.text = "GPS: ${if (hasGps) "ATTIVO ✓" else "NON CONCESSO"}\nPunto B attivo: $dest"
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
