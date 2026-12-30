# ESP32 am RS485-Port

Quelle: Schaltplan der Forge-Platine V4.0h (`board/V40h/FORGE_BASE_II-SCHEMA1.png` und `-SCHEMA6.png` im PCB-Repository des Originals). Andere Platinenversionen sind noch nicht geprüft.

## Ports des Forge

Zwei RJ45-Buchsen, jede mit eigenem **Full-Duplex**-Transceiver an 3,3 V (getrennte Paare für Senden und Empfangen, kein Richtungs-Pin, Pinout wie MAX3490/SN65HVD379). 120 Ω Abschluss am Empfänger. Standard 38400 8N1.

| RJ45-Pin | Buchse 1 „Master“ (USARTC1) | Buchse 2 „Slave“ (USARTD1) |
|---|---|---|
| 1 | A (RX+) | Y (TX+) |
| 2 | B (RX−) | Z (TX−) |
| 3 | Y (TX+) | A (RX+) |
| 6 | Z (TX−) | B (RX−) |
| 7 | PWR.ON | – |
| 8 | GND | GND |
| 4, 5 | – | – |

- Die Belegung ist gekreuzt: Ein 1:1-Patchkabel verbindet Buchse 1 eines Geräts mit Buchse 2 des nächsten.
- **Keine Versorgung auf den Buchsen.** Der ESP braucht eine eigene Stromversorgung.
- PWR.ON (Pin 7, nur Buchse 1): Pegel und Richtung noch unklar, nicht anschließen.

## Welche Buchse?

**Die Brücke gehört an Buchse 1 („Master“).** Befehle wertet der Forge nur auf USB, auf Buchse 1 und auf Kanal 2
(USARTD0, siehe unten) aus. Was an Buchse 2 („Slave“) ankommt, hält er für die Antwort eines nachgeschalteten Geräts:
Er zählt die Adresse hoch und reicht die Zeile nach oben weiter, ausgeführt wird nichts (Firmware,
`src/cmd/cmd_route.c`, `cmd_check4buffer`).

Buchse 1 ist nur offen, wenn der **IR-Empfänger ausgeschaltet** ist, denn beide teilen sich den Anschluss
(`iface_init`). Der Forge entscheidet das beim Start, nach dem Umschalten also neu starten.

## Brücke

Die RJ45 der Brücke ist wie Buchse 2 eines vorgeschalteten Forge belegt, ein 1:1-Patchkabel führt in Buchse 1:

| ESP32 | Transceiver (z. B. MAX3490, 3,3 V) | RJ45 der Brücke | Buchse 1 des Forge |
|---|---|---|---|
| GPIO17 (TX, einstellbar) | DI | Y → Pin 1, Z → Pin 2 | A, B (Empfang) |
| GPIO16 (RX, einstellbar) | RO | A ← Pin 3, B ← Pin 6 (120 Ω zwischen A und B) | Y, Z (Senden) |
| GND | GND | Pin 8 | GND |
| 3V3 | VCC | – | – |

Pin 7 (PWR.ON) der Brücke bleibt frei.

Boards: klassischer ESP32 (`esp32dev`, Vorgabe) oder ESP32-S3 (`esp32-s3-devkitc-1`), mit denselben GPIOs.

## Ohne Transceiver: X-EXT_AUDIO

Kanal 2 (USARTD0) liegt mit 3,3-V-TTL auf der Stiftleiste X-EXT_AUDIO (2x4), Standard 19200 8N1:

| ESP32 | X-EXT_AUDIO |
|---|---|
| TX | Pin 6 (RTX.BT.RX, Eingang des Forge) |
| RX | Pin 8 (RTX.BT.TX, Ausgang des Forge) |
| GND | Pin 1 oder 7 |

Dafür in menuconfig die Baudrate der Brücke auf 19200 stellen. Den ESP nicht aus den 3,3 V an Pin 2 versorgen: Das WLAN zieht
Spitzen um 0,5 A, die Belastbarkeit ist unbekannt.

## Offen

- Nichts davon ist bisher am Gerät bestätigt; die Angaben stammen aus Schaltplan und Firmware (Test: #69).
- Versorgung aus dem Bordnetz (12 V → 3,3 V).
