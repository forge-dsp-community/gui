# Android-App: CamillaDSP-Steuerung (#48) und GALA aus GPS (#49)

Beides gibt es nur in der Android-App. Stand: gebaut und mit Unit-Tests geprüft, am Headunit noch nicht getestet.

## CamillaDSP (#48)

**Erkennung.** Die App versucht beim Start und danach alle 15 s, den Websocket von CamillaDSP auf
`ws://127.0.0.1:<Port>` zu öffnen (Vorgabe 1234, einstellbar auf der Seite, gespeichert im Browser-Speicher der App).
Erst wenn er einmal antwortet, erscheint *CamillaDSP* im Menü (Signalweg) und bleibt bis zum Ende der Sitzung. Im
Browser und in der Desktop-App gibt es die Seite nicht. Die Seite funktioniert auch ohne verbundenen Forge.

**Erwartung an den Systemdienst.** camilladsp 4.x mit `-a 127.0.0.1 -p 1234` (ohne Authentifizierung, nur localhost)
und einer Startkonfiguration mit `devices.volume_limit` ≤ 0. Bei jedem Ratenwechsel startet der Dienst camilladsp mit
neuer Rate neu; der Websocket ist dann kurz weg. Die App verbindet sich jede Sekunde neu, solange er fehlt.

**Protokoll.** JSON wie in `websocket.md` von CamillaDSP 4.1: Befehle ohne Argument als String (`"GetState"`), mit
Argument als Objekt (`{"SetConfigJson": "…"}`), Antworten `{"<Befehl>": {"result": "Ok", "value": …}}`. Die Antworten
kommen in der Reihenfolge der Anfragen. Kein Zusatzprogramm nötig (`src/lib/camilla/client.ts`).

**Seite.**
- Zustand (`GetState`, `GetStopReason`), Rate der Konfiguration und gemessene Rate (`GetCaptureRate`), Puffer
  (`GetBufferLevel`), Last, Ratenausgleich, übersteuerte Samples (zurücksetzbar), Lautstärke/Stumm (nur Anzeige).
- Pegel Ein/Aus je Kanal (RMS als Balken, Spitze als Strich, `GetSignalLevelsSinceLast`), viermal je Sekunde, solange
  die Seite offen ist.
- **FIR je Abtastrate:** Dateiname je Seite mit `$samplerate$` (Vorgabe
  `/data/vendor/camilladsp/coeffs/fir_$samplerate$_L.wav` bzw. `_R`), Absenkung davor (≤ 0 dB, Vorgabe −3 dB), Begrenzer
  bei 0 dBFS danach. *Alle Raten prüfen* lässt camilladsp die Konfiguration für 44,1/48/88,2/96 kHz validieren
  (`ValidateConfigJson`, liest die WAV-Dateien), ohne sie zu laden. *Laden* setzt sie mit `SetConfigJson`.
- **Konfiguration aus Datei:** JSON-Datei mit `filters`, `mixers`, `processors`, `pipeline` (z. B. vom DSP-Assistenten).
  YAML geht nicht: camilladsp wandelt über den Websocket nicht von YAML nach JSON, die Sicherheitsprüfung braucht JSON.
- **Bypass:** setzt `bypassed: true` an allen Filter-Schritten der Pipeline (Mixer bleiben, sie verteilen Kanäle).
- **Durchreichen laden:** leere Pipeline, danach gilt nach dem nächsten Neustart wieder die Vorlage des Dienstes.

**Nur die Verarbeitung.** Die App übernimmt `devices` immer aus der laufenden Konfiguration (Rate, Format, ALSA-Karten
gehören dem Dienst) und ersetzt nur `filters`, `mixers`, `processors`, `pipeline`. `volume_limit` wird dabei auf
höchstens 0 dB gesetzt, nie angehoben.

**Nie lauter (`checkSafe`, `src/lib/camilla/config.ts`).** Abgelehnt wird, ohne etwas zu senden:
- `devices.volume_limit` fehlt oder > 0 dB (camilladsp nimmt sonst +50 dB);
- jedes `gain` > 0 dB (linear |g| > 1): Gain, Biquad (Peaking, Shelf), Mixer-Quellen; `gains` > 0 (GraphicEqualizer),
  `makeup_gain`, `low_boost`/`high_boost` > 0;
- Loudness-Filter (hebt nur an), Volume-Filter ohne `limit` ≤ 0;
- Mixer-Ausgänge, deren Quellen zusammen (linear addiert) über 0 dB liegen.

Die Main-Lautstärke von camilladsp stellt die App nie (`SetVolume` wird nicht benutzt). Ein FIR kann Spitzen über
0 dBFS erzeugen; dafür Absenkung und Begrenzer (die Prüfung kann den Betrag der Koeffizienten nicht beurteilen).

**Nach einem Neustart.** Der Dienst startet camilladsp bei jedem Ratenwechsel aus seiner Vorlage. Mit *Nach Neustart
wieder laden* (Vorgabe an) merkt sich die App die geladene Verarbeitung und setzt sie nach dem Wiederverbinden erneut,
mit derselben Prüfung. Das geht nur, solange die App (WebView) läuft; zwischen Neustart und erneutem Laden läuft für
Sekundenbruchteile die Vorlage (bei der Vorlage des ROMs: Durchreichen mit 0 dB).

## GALA aus GPS (#49)

- Schalter im GALA-Block (Steuerblöcke): *Geschwindigkeit aus der App* Aus/GPS, Vorgabe Aus (`speedSource` in den
  Einstellungen des Dienstes). Beim Einschalten fragt Android nach der Standortberechtigung (genau), vorher nie.
- Der Hintergrunddienst (`service/GpsSpeed.kt`, `service/SpeedFilter.kt`) hört auf den GPS-Provider (1 Hz). Ein Fix
  zählt mit Geschwindigkeit, höchstens 2,5 s alt und Geschwindigkeitsgenauigkeit ≤ 3 m/s (falls gemeldet). Glättung
  exponentiell (α = 0,5 je Fix), unter 3 km/h gilt 0 km/h, höchstens 300 km/h.
- Gesendet wird `set.1 system.kmh=N` jede Sekunde, bei kürzerer Zeitüberschreitung des Blocks (Sets 3) in deren halber
  Zeit, mindestens alle 200 ms. Nur wenn der wirksame GALA-Block (der erste eingeschaltete) die Quelle „Befehl“ hat;
  die Blöcke liest der Dienst beim Verbinden und nach Änderungen an den Steuerblöcken. Während eines Firmware-Updates
  sendet er nichts.
- Ohne gültigen Fix sendet er nichts; die Firmware fällt nach der Zeitüberschreitung auf 0 km/h.
- Die GALA-Anzeige zeigt Zustand (wartet auf Berechtigung, abgelehnt, Standort aus, kein Fix, Fix), die geglättete
  Geschwindigkeit und ob gesendet wird. Die Testgeschwindigkeit ist bei GPS ausgeblendet.
- Hintergrund: Der Dienst läuft mit dem Vordergrund-Typ `location` zusätzlich zu `connectedDevice`. Android erlaubt
  diesen Typ nur, wenn die App vorne war; nach einem Neustart des Headunits beginnt GPS deshalb erst, wenn die App
  einmal geöffnet wurde (Anzeige „GPS erst nach dem Öffnen der App“).
- Später möglich, nicht umgesetzt: Fahrzeug-Tempo des Systems (Werte der Fahrzeug-App in `Settings.System`) als
  weitere Quelle in `SpeedSource`.

## Tests

- `tests/camilla.test.ts`: Websocket-Client gegen einen nachgebauten camilladsp (Reihenfolge, Fehler, Abbruch),
  Sicherheitsprüfung, Bypass, FIR je Rate, Wiederladen nach Neustart mit anderer Rate.
- `tests/gala.test.ts`: Anzeige der GPS-Speisung.
- `android/app/src/test/…/SpeedFilterTest.kt`: Fixe, Glättung, Verlust des Fix, Sendetakt, GALA-Block, Einstellung.
