# Disint Copilota (Android Auto)

App Android Auto nativa (`androidx.car.app:app:1.7.0`, categoria `NAVIGATION` con `MapWithContentTemplate` + `Surface` Canvas HUD) progettata per chi è al volante.

## Funzionalità principali
1. **Benzina 30 km (Zona vs Autostrada):** scansiona dinamicamente il raggio di 30 km dal GPS attuale (via API `disint.it/carburanti`), separa i distributori di zona dalle aree di servizio autostradali, mostra il risparmio su 50 L e avvia il navigatore in 1 tap.
2. **Percorso A → B dinamico:** Punto A automatico dal GPS + Punto B scelto di volta in volta in plancia via **ricerca vocale / tastiera (`SearchTemplate`)**, recenti, oppure **Condividi → Disint Copilota** da Google Maps sul telefono. Confronta in tempo reale *Autostrada* vs *Statale (senza pedaggi)*.
3. **Radar Guida & Cam Avanti:** vento/raffiche sui viadotti, temperatura/rischio ghiaccio, visibilità e webcam ordinate secondo la tua direzione di marcia GPS con snapshot live.
4. **Briefing Vocale 1-Tap TTS:** riassunto vocale rapido di carburanti 30 km, percorso A → B e radar guida.

## Compilazione APK automatica
Ogni push su `main` compila automaticamente `app-debug.apk` tramite GitHub Actions (artifact **DisintCopilota-APK**).
