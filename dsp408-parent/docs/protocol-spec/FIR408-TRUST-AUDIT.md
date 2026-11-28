# FIR408 Library Trust Audit

Stand: 2026-11-27
Gerät der Live-Prüfung: `FIR408 V0113P`

## Sicherheitsregel im Controller

Beim FIR408 werden Speicherstellen nur noch als Gerätebestätigung verwendet,
wenn ihr Library-Status eindeutig `observed`, `confirmed` oder `verified`
enthält und nicht gleichzeitig als `predicted`, `inferred`, `derived`,
`partial`, `unknown`, `absent` oder `unsupported` gekennzeichnet ist.

Ein vollständiger Blockscan darf dadurch keine gesendeten Werte mehr mit
vermuteten Daten überschreiben. Die normale DSP408-Library bleibt von dieser
strikten FIR408-Regel unberührt.

## Schreibsperre für normale APIs

HTTP, Shell, Matrix und JSON-Presets laufen durch dieselbe zentrale
Schreibprüfung. Ein nicht bestätigter FIR408-Schreibpfad wird vor dem
Netzwerkversand abgebrochen. HTTP meldet dafür `409 unsupported_operation`;
Shell und Matrix melden `Unsupported`.

| Bereich | Normal freigegeben |
|---|---|
| Phase | InA–InD, Out1–Out8 |
| Output-PEQ | Out1–Out8 |
| Input-PEQ | InA–InD |
| Input-GEQ | keiner; auf FIR408 nicht vorhanden |
| Input-Gate | InA–InD |
| IIR-Crossover HP/LP | Out1–Out8 |
| Input-Kompressor | InA–InD |
| FIR/IIR-Verarbeitungsmodus | Out1–Out8 |
| FIR-Generator | Out1, Out2 und Out8 |
| externer FIR-Upload | InA, InB, Out1 und Out8 |

Beim Output-Crossover ist das aktuelle FIR408-Befehlsformat direkt auf Out1
und Out8 beobachtet. Die Ausgangsnummer ist linear und entspricht den bereits
bestätigten Gain-, Mute-, Matrix- und PEQ-Befehlen. Alle acht Ausgänge sind
verfügbar. Der Controller übernimmt beim Schreiben das gespeicherte Q-Byte
und prüft danach beide Filter des Ausgangs. Für den FIR/IIR-Modusbefehl
liegen Markerprüfungen aller acht Ausgänge vor. Eingangs-Crossover bleiben
gesperrt. Die Kurzform für Eingänge stammt aus DSP408-Aufzeichnungen, und
der FIR408-Editor stellt die Eingangsfilter außerhalb der sichtbaren
Bedienfläche dar.

Der Raw-Befehl bleibt absichtlich verfügbar, um neue Protokollfelder
kontrolliert zu untersuchen. Er umgeht die Schreibprüfung und ist deshalb kein
normaler Fernsteuerungsweg.

Der direkte HTTP-Gain-Pfad wird außerdem nur noch als
`/channels/{channelId}/gain` erkannt. Dadurch überschreibt er nicht mehr die
verschachtelten PEQ- und GEQ-Gain-Endpunkte.

## Automatisch zugelassene Readbacks

| Bereich | Zugelassener Umfang | Grundlage |
|---|---:|---|
| Gain | InA–InD, Out1–Out8 | Live-Markerprüfung und kompletter 32-Block-Scan |
| Mute | alle 12 Kanäle bei erkannter Firmware FIR408 V0113P | einzelner Bitwechsel mit zwei übereinstimmenden Wiederherstellungs-Dumps pro Kanal |
| Phase | InA–InD, Out1–Out8 | kanalweiser 0°/180°/0°-Marker mit drei vollständigen 32-Block-Dumps |
| Delay | alle 12 Kanäle | kontrollierte Write/Read-Differenzen |
| Matrix-Routing | Out1–Out8 | alle Ausgangsmasken beobachtet |
| Matrix-Crosspoint-Gain | 32 Crosspoints | vollständiger Dump-Diff |
| Output-Crossover | Out1–Out8 | Original-GUI-Werte gegen vollständigen Live-Dump geprüft; aktive Flanken und Bypass bestätigt |
| Output-PEQ | Out1–Out8 | alle Werte, Filtertypen und Bypass-Bits gegen Original-GUI und Live-Dump geprüft |
| Input-PEQ | InA–InD | differenzierte Feldmarker in InA/InD, GUI-Dump-Abgleich in InB/InC und Bypass-Prüfung aller Bänder |
| Input-Gate | InA–InD | Marker für alle Felder in InA/InD, Attack-Marker und GUI-Dump-Abgleich in InB/InC |
| Input-Kompressor | InA–InD | vollständige Records gegen die Original-GUI geprüft |
| Limiter-Parameter | Out1–Out8 | vollständiger Min/Max-Write/Read-Diff |
| Runtime-Meter | physischer Payload und dB-Kalibrierung | FIR408-LAN-Messreihe |
| Runtime-Limiterstatus | Out1–Out8 Bitmaske | Zuordnung der Anzeigen im Originaleditor mit Emulator geprüft |

## Nicht als Bestätigung zugelassene Readbacks

| Bereich | Grund | Verhalten |
|---|---|---|
| Testtonquelle und Sinusfrequenz | Die DSP408-Altpositionen in Block `0x1C` tragen auf FIR408 die PEQ-Bypass-Masken von InA und InB. Beim aufgezeichneten Wechsel auf Sinus blieb der Block unverändert. | Der Controller verwendet für FIR408 keinen Block-Decoder für den Testton. Die `0x39`-Schreibframes sind belegt. |
| Input-GEQ | auf FIR408 laut Library nicht vorhanden | Decoder leer, Schreibzugriff gesperrt |
| historischer Output-Kompressor | falsche Alt-Hypothese; FIR408-Kompressor liegt auf InA–InD und die alten Adressen überlappen Output-PEQ | als `stale` markiert und nicht verwendet |
| Crossover Inputs | aus DSP408 oder Stride vorhergesagt | keine Gerätebestätigung |
| Flankensteilheit bei gebypasstem Crossover | Die beiden Bytes nach den aktiven Filtermodi enthalten Q-Indizes. | Frequenz und Bypass bleiben lesbar. Eine gemerkte Flankensteilheit erscheint als unbestätigt. Ohne gemerkte Auswahl bleibt sie `null`. |
| Output-PEQ Filtertyp-Defaults | Library-Baseline nur vorhergesagt | nicht mehr als Fallback für Teilwrites benutzt |

## Meter-Vertrauen

Die LAN-Messreihe belegt die physische `0x40`-Antwort und die empirische
Pegelskala des Controllers. Der v1.12-Editor ordnet die zwölf Slots der Reihe
nach InA–InD und Out1–Out8 zu. Der Editor nutzt die unteren vier Bits an
Payload-Offset 40 für Eingangs-Kompressor- und Limit-Anzeigen abhängig vom
Ratio-Wert. Bei den aufgezeichneten CLIP-Wechseln aller vier Eingänge blieb
dieses Byte `00`. An Offset 41 liegen die acht
Ausgangs-Limiterbits. Der Editor prüft vor der Anzeige zusätzlich die
Reglerpositionen für Ratio und Threshold. Die Bitzuordnung stammt aus dem
Editor-/Emulatortest. Ein eigenständiger physischer Test aller acht
Limiteranzeigen bleibt offen. Die Bytes 42 bis 45 speisen die
DSP-Auslastungsanzeige des Editors. Die Einheit des Firmware-Rohwerts
bleibt offen.

Für `FIR408 V0113P` wertet der Controller die gemessenen CLIP-Grenzen je
Kanal aus den gepackten Float32-Slots aus. Die HTTP-API liefert `clipActive`
als `null`, wenn der Slot-Wert zwischen den beobachteten OFF- und ON-Grenzen
liegt. `clipThresholdConfirmed` kennzeichnet dabei die vorhandene Messreihe.
Ohne gemeldete Firmwareversion nutzt Java den früheren Schätzwert für InA
und InB.

Die HTTP-API unterscheidet deshalb:

- `levelConfirmedFromDevice`: echter Runtime-Payload empfangen
- `channelMappingConfirmed`: die Library kennzeichnet die Zuordnung der Meter-Slots als belegt
- `levelCalibrationConfirmed`: Raw-to-dB-Modell am FIR408 gemessen
- `limiterMappingConfirmed`: die Library kennzeichnet die Zuordnung der Limiter-Bits als belegt

## FIR-Upload und Filterwerte

Der Controller setzt beim externen FIR-Upload zuerst den Namen mit `0x5B`,
sendet die `0x4E`-Koeffizientenblöcke in aufsteigender Reihenfolge und setzt
bei Eingängen abschließend den gespeicherten Bypass mit `0x4F` auf null.
Nach den ACKs prüft er Dateiname, Tap-Anzahl sowie den Eingangs-Bypass oder
den Ausgangsfiltertyp. Bei 512 Taps prüft er auf InA, InB und Out8 zusätzlich
jedes Koeffizientenwort über `0x56`. Auf Out1 prüft die Implementierung die
Metadaten. Die archivierten externen Out1-Proben enden vor dem Startfenster
630. Die Prüfungen beziehen sich auf den gespeicherten Zustand.

Die v1.12-Formressource belegt Bartlett (`0x01`) und Hanning (`0x02`).
Der Controller akzeptiert beide Namen und behält die bisherigen Aliasse bei.
Für FIR408 V0113P berechnet der Controller den angezeigten PEQ-Q-Wert
als Näherung aus dem gelesenen Selektor. Für Schreibbefehle bleiben der
Selektor und die bisherige Umrechnung eingegebener Q-Werte maßgeblich.

Die Katalogbelege und Firmware-Grenzen stehen im FIR408-Katalogaudit
(`docs/FIR408-LIBRARY-AUDIT.md`) des [DSP408-Raider-Projekts](https://github.com/DoctorRemoteControl/DSP408-Raider).

## Phase-Verifikation

Der Raider-Prüfer `Fir408PhaseReadVerifier` hat für jeden der zwölf Kanäle
separat `0° -> 180° -> 0°` geschrieben und nach jedem Zustand alle Blöcke
`0x00..0x1F` gelesen. Pro Kanal änderte sich genau ein Byte, die gespeicherten
`u16le`-Werte waren jeweils `0 -> 1 -> 0`, und jeder Wiederherstellungs-Dump
entsprach dem zugehörigen 0°-Dump bytegenau. Auch der vollständige Endzustand
entsprach dem Ausgangsdump.

Elf der zwölf aus der normalen DSP408-Library übernommenen Speicherstellen
waren für den FIR408 falsch; nur Out2 lag zufällig an derselben Position.
Die API gibt Phase und Delay nun zusammen mit ihren eigenen
`ConfirmedFromDevice`-, `Dirty`- und `lastUpdateSource`-Feldern aus.

## Gate-Verifikation

Der Raider-Prüfer `Fir408GateReadVerifier` hat für InA und InD jedes der vier
Gate-Felder einzeln auf einen weit entfernten Markerwert gesetzt und danach
sofort das vollständige Originaltupel wiederhergestellt. Vor und nach jedem
Schritt wurden alle Blöcke `0x00..0x1F` gelesen. Attack, Release und Hold
änderten jeweils beide Bytes des gespeicherten `u16le`-Werts; Threshold blieb
im gültigen Bereich unter 256 und änderte deshalb nur das Low-Byte.

Beobachtete Payload-Offsets:

| Eingang | Block | Attack | Release | Hold | Threshold |
|---|---:|---:|---:|---:|---:|
| InA | `00` | 29 | 31 | 33 | 35 |
| InD | `08` | 43 | 45 | 47 | 49 |

Alle acht Markerläufe wurden bytegenau zurückgesetzt; auch der vollständige
Enddump entsprach dem Ausgangsdump. Die vererbten InD-Positionen waren falsch.
Die anschließend abgelesenen Original-GUI-Werte von InB und InC stimmen
bytegenau mit den aus dem 138-Byte-Stride ermittelten Speicherstellen überein.
Der Hardwaretest vom 26. November bestätigt dort zusätzlich die
Attack-Speicherstellen mit reversiblen Markern. HTTP `state` liefert alle
vier Eingänge als bestätigte `inputGates`.
Shell- und Matrix-`state` verwenden dieselben Core-Zustände.

## Nächste kontrollierte Prüfungen

1. Die zwölf Meter-Slots und acht Ausgangs-Limiteranzeigen einzeln mit
   unterscheidbaren Signalen am Gerät prüfen.
2. Input-Crossover einzeln bestätigen, bevor dessen normaler Schreibpfad
   freigegeben wird.
3. Weitere FIR-Uploads per Readback prüfen und den aktiven Audio-Pfad bei
   geändertem Eingangs-Bypass messen.
4. Bei gebypassten Crossovern prüfen, ob der Editor die erinnerte Steilheit
   außerhalb des normalen Parameterdumps gespeichert wird.
