# dsp408-http

HTTP/JSON control API for the DSP408/FIR408 runtime.

## Bundle

- Maven artifact: `de.drremote:dsp408-http`
- OSGi symbolic name: `de.drremote.dsp408.http`
- Bundle name: `DSP408 HTTP`
- Requires service: `de.drremote.dsp408.api.DspService`

## Purpose

This bundle exposes `DspService` through an explicitly registered OSGi HttpService servlet. It is useful for scripts, dashboards, integrations and smoke tests without using the Karaf shell.

The API runs independently of the [optional mobile LAN controller](../../docs/MOBILE-LAN-APP.md).
`dsp408-http` leaves `/app/` disabled. `dsp408-web` enables the packaged interface
through PID `de.drremote.dsp408.web`, property `enabled=true`; no frontend runtime
is needed. See [headless server](../../docs/HEADLESS-SERVER.md) for managed setup.

## Servlet

- Class: `DspApiServlet`
- Pattern: `/api/v1/*`

In managed mode, prefix device operations with `/api/v1/dsps/{dspId}`, for
example `GET /api/v1/dsps/main/meters`. Unqualified device operations use the
default DSP in static mode and return HTTP 409 in managed mode. Health,
OpenAPI, device listing and the registry retain their server-wide paths.
See the [device registry examples](../../docs/HEADLESS-SERVER.md#register-and-operate-devices).

## Useful Endpoints

- `GET /api/v1/health`
- `GET /api/v1/help`
- `GET /api/v1/openapi.json`
- `GET /api/v1/capabilities`
- `POST /api/v1/parameters/write`
- `GET /api/v1/devices` / `POST /api/v1/devices` (persistent managed definitions)
- `GET /api/v1/devices/{id}` / `DELETE /api/v1/devices/{id}`
- `GET /api/v1/dsps`
- `GET /api/v1/dsps/{dspId}/state`
- `GET /api/v1/dsps/{dspId}/settings-cache`
- `GET /api/v1/dsps/{dspId}/control-state`
- `GET /api/v1/events?dspId={dspId}` ([cached state and meter stream](../../docs/LIVE-UPDATES.md#subscribe))
- `POST /api/v1/dsps/{dspId}/connection/connect`
- `POST /api/v1/dsps/{dspId}/channels/{channelId}/gain`
- `GET /api/v1/state`
- `GET /api/v1/deviceinfo`
- `POST /api/v1/connection/connect`
- `POST /api/v1/connection/reconnect`
- `POST /api/v1/connection/disconnect`
- `POST /api/v1/device/login`
- `POST /api/v1/preset/load`
- `POST /api/v1/preset/store`
- `GET /api/v1/preset/directory`
- `GET /api/v1/preset/export`
- `POST /api/v1/preset/name/read`
- `POST /api/v1/preset/validate`
- `POST /api/v1/preset/apply`
- `GET /api/v1/channels`
- `GET /api/v1/channels/{channelId}`
- `GET /api/v1/channels/{channelId}/crossover`
- `GET /api/v1/links`
- `POST /api/v1/links/plan` / `POST /api/v1/links/apply`
- `GET /api/v1/matrix`
- `GET /api/v1/matrix/{outputId}`
- `GET /api/v1/channels/{channelId}/gate`
- `GET /api/v1/channels/{channelId}/geq` (confirmed input bands in the synchronized DSP408 V0104 settings cache)
- `GET /api/v1/channels/{channelId}/meter`
- `POST /api/v1/channels/{channelId}/name`
- `POST /api/v1/channels/{channelId}/gain`
- `POST /api/v1/channels/{channelId}/mute`
- `POST /api/v1/channels/{channelId}/unmute`
- `POST /api/v1/channels/{channelId}/phase`
- `POST /api/v1/channels/{channelId}/delay`
- `POST /api/v1/delay-unit`
- `POST /api/v1/matrix/route`
- `POST /api/v1/matrix/crosspoint-gain`
- `POST /api/v1/channels/{channelId}/crossover/{hp|lp}`
- `POST /api/v1/channels/{channelId}/crossover/{hp|lp}/{frequency|slope|bypass}`
- `POST /api/v1/fir/mode`
- `POST /api/v1/fir/generator`
- `POST /api/v1/fir/upload`
- `POST /api/v1/channels/{channelId}/peq/{peqIndex}`
- `GET /api/v1/peq` / `GET /api/v1/peq/{channelId}` (decoded values, bypass and device-confirmation state)
- `POST /api/v1/channels/{channelId}/peq/{peqIndex}/{frequency|q|type|bypass}`
- `POST /api/v1/channels/{channelId}/peq/{peqIndex}/q/raw`
- `POST /api/v1/channels/{channelId}/peq/{peqIndex}/gain`
- `POST /api/v1/channels/{channelId}/peq/{peqIndex}/gain/code`
- `POST /api/v1/channels/{channelId}/input-peq/{peqIndex}`
- `POST /api/v1/channels/{channelId}/input-peq/{peqIndex}/{frequency|q|gain|type|bypass}`
- `POST /api/v1/peq/bypass-all` (`{"bypass":true}`; preflights and updates all 104 PEQs)
- `POST /api/v1/channels/{channelId}/geq/{bandIndex}/gain`
- `POST /api/v1/channels/{channelId}/gate`
- `POST /api/v1/channels/{channelId}/gate/{threshold|hold|attack|release}`
- `GET /api/v1/channels/{channelId}/compressor`
- `POST /api/v1/channels/{channelId}/compressor`
- `GET /api/v1/channels/{outputId}/limiter`
- `POST /api/v1/channels/{channelId}/limiter`
- `GET /api/v1/test-tone` (DSP204 and DSP206 LAN, DSP408 V0104/V0104P LAN and USB)
- `POST /api/v1/test-tone/source`
- `POST /api/v1/test-tone/sine`
- `POST /api/v1/test-tone/off`
- `GET /api/v1/meters`
- `POST /api/v1/meters/read`
- `GET /api/v1/blocks`
- `GET /api/v1/blocks/{blockIndex}`
- `POST /api/v1/blocks/{blockIndex}/read`
- `POST /api/v1/blocks/scan`
- `GET /api/v1/volume`
- `POST /api/v1/volume/{up|down|mute|unmute|refresh}`
- `POST /api/v1/volume/{set|step}`
- `POST /api/v1/raw`
- `POST /api/v1/command`

## DSP test tone

Open **Test tone** in the browser for DSP408 V0104/V0104P connected over LAN
or USB, or DSP204 or DSP206 V0104/V0104P connected over LAN. Opening the panel reads the stored settings. Choose a
source and, for sine, one of the 31 frequencies from 20 Hz to 20 kHz.
**Apply test tone** sends the change. Select **Analog input** to stop the
generator and restore the input path.

`GET /api/v1/test-tone` reads the stored source and sine selector from the
connected DSP. It returns `sourceRaw`, `sineSelectorRaw` and the frequency
list `sineFrequenciesHz` in selector order, plus the `writable` flag.
The GET response sets `writable` to `false` on DSP408 V0104P and on DSP408
V0104 over USB. Invalid stored words are
returned as raw values. In a multi-device server, use
`/api/v1/dsps/{dspId}/test-tone` and the corresponding device-specific
write paths.

The existing `/api/v1/test-tone/source`, `/sine` and `/off` operations
perform checked changes on LAN for DSP408 V0104 and DSP204/206
V0104/V0104P. They return success after matching the ACK and reading both
generator words from the addressed final block. If confirmation fails, the
Controller disconnects so the caller can reconnect and check the stored state.
Source changes preserve a valid sine selector. Analog input disables the
generator and uses selector zero to recover an out-of-range stored selector.
The generator is global and the command carries no amplitude setting.

## Compact DSP dynamics

On DSP204 and DSP206 V0104/V0104P LAN connections, select a physical channel under **Inputs** or **Outputs**
and choose its gate, compressor or limiter. Its controls use these existing GET and POST paths.

| Channel | Path | POST fields |
| --- | --- | --- |
| InA or InB | `/api/v1/channels/{channelId}/gate` | `thresholdDb`, `holdMs`, `attackMs`, `releaseMs` |
| Physical output | `/api/v1/channels/{channelId}/compressor` | `thresholdDb`, `ratio`, `attackMs`, `releaseMs`, `kneeDb` |
| Physical output | `/api/v1/channels/{channelId}/limiter` | `thresholdDb`, `attackMs`, `releaseMs`, optional `kneeDb` |

The explicit reads report fresh settings and `compactWritable`. Gate threshold
runs from −90 to 0 dB in 0.5 dB steps. Output threshold runs from −90 to
+20 dB in 0.5 dB steps. Attack is 1–999 ms, release is 10–3000 ms, and gate
hold is 10–999 ms. Knee is 0–12 dB. The output compressor uses the editor's
ratio labels from `1:1.0` through `LIMIT`. Gate threshold −90 dB, compressor
ratio `1:1.0` and limiter threshold +20 dB bypass their native effects. The
limiter has a fixed hardware ratio. Omitting `kneeDb` preserves its current
value. Input compressor controls are unavailable on these compact models.

The server requires an independent channel with valid link metadata and reads
all settings needed for that channel before sending. It verifies the complete
gate or compressor-and-limiter pair, plus the unchanged bank links, after
the ACK. Linked targets are read-only. A post-submit mismatch invalidates the
connection. The panel LIMIT indicator uses the latest confirmed ratio and
limiter threshold.

### DSP408 V0104P readback

The same individual GET paths read gates on InA–InD and compressors and
limiters on Out1–Out8 over TCP and USB. The responses set
`compactWritable` to `false`. The channel and control-state responses include
both crossover filters read when the connection opened, with
`lanWriteSupported` set to `false`.

## Compact DSP matrix

Open **Overview → Matrix** to read the input assignments and mix gain for each
physical output. On a writable compact DSP connection, click **On** or **Off**
in a cell to toggle that route and keep the other assignments. Edit the gain in
the same cell. The matrix shows the device's confirmed state after readback.

On DSP204 and DSP206 V0104/V0104P LAN connections, `GET /api/v1/matrix`
reads all physical output rows and `GET /api/v1/matrix/{outputId}` reads one.
Each row reports the stored `routeMask`, InA and InB crosspoint gains, and
`compactWritable`. The supported complete masks are zero through three.
If a row contains unknown route bits or an out-of-range gain word, it is
read-only until its device state is corrected. The general state endpoint
uses the cached matrix values.

Use `POST /api/v1/matrix/route` with
`{"output":"out4","inputs":["ina","inb"]}` to route both inputs. An empty
`inputs` array clears both assignments. Use
`POST /api/v1/matrix/crosspoint-gain` with
`{"output":"out4","input":"inb","db":-20.9}` to set one crosspoint gain.
Gains range from −60 to 0 dB. The device uses 0.5 dB steps below −20 dB and
0.1 dB steps above it. The controller follows the editor's truncation toward
zero. At the −60 dB endpoint the DSP coefficient is zero, even when the
source is routed. A gain edit on an unrouted source changes its stored gain.

The firmware applies these edits only to the targeted output, including
linked owners and followers. The Controller reads the complete row and all
output bank link words before sending. It confirms the expected row and
unchanged links after the ACK. A failed write confirmation invalidates the
connection.

## Compact DSP parametric EQ

On DSP204 and DSP206 V0104/V0104P LAN connections, use
`GET /api/v1/peq/{channelId}` to read a physical channel's current bands and
channel-wide bypass. `GET /api/v1/peq` reads all physical channels. Band
numbers are one-based, 1–8 for input and 1–9 for output. The band field
`bypass` is the individual stored flag. The channel field `globalBypass`
is the independent channel-wide flag.

Use `POST /api/v1/channels/{channelId}/input-peq/{peqIndex}` for inputs or
`POST /api/v1/channels/{channelId}/peq/{peqIndex}` for outputs. For example,
send `{"type":"Peak","hz":1000,"q":1,"gainDb":-3.19,"bypass":false}`. On the
output route, omitting `bypass` preserves the stored flag. Gain accepts
−12 to +12 dB and is truncated toward zero to tenths. Only targets outside a linked group
are writable. Before and after transmission the Controller reads the
entire selected channel's PEQ records, its individual bypass word, both
channel-wide bypass words and all selected-bank link words. A failed write
confirmation invalidates the connection. The channel-wide bypass is read-only
on these models.

## DSP408 channel links

Use `GET /api/v1/dsps/{dspId}/links` to read the physical link banks.
`GET /api/v1/dsps/{dspId}/capabilities` exposes `channelLinksWritable` for
the selected connection. See the [channel link guide](../../docs/CHANNEL-LINK-EDITOR.md)
for supported firmware and transports, plan and apply requests, and
recovery after an interrupted edit.

## DSP408 crossover readback

On DSP408 and DSP204/206 V0104 or V0104P, open **Crossover** on a physical
channel or press **Read crossover** to read both stored passes. The browser
also reads the output filters of FIR408 V0113P. **Crossovers**
reads the physical outputs and lets you select a row. Unsupported
or failed reads show the unavailable values.

LAN edits are offered on DSP408 V0104 and both compact models after both
passes and a valid independent group have been read. Select a pass, frequency
and slope or bypass to update it. A fresh read also updates the membership
shown on the channel cards. Other supported transports and DSP408 V0104P
provide read-only values here.

`GET /api/v1/channels/{channelId}/crossover` and
`GET /api/v1/dsps/{dspId}/channels/{channelId}/crossover` return a
`CrossoverDto` from fresh addressed parameter replies. Out2 spans blocks
`0D` and `0E`, so both replies must be complete. A bypassed pass retains
`frequencyHz` and returns `slope: null`. An invalid pass is returned as
`null`.

On DSP408 V0104 over LAN, `POST /api/v1/channels/{channelId}/crossover/hp`
and the corresponding `/lp` endpoint support complete edits and the existing
`/{field}` routes support partial edits. Before sending a write, the controller
reads both passes and every link mask in the addressed input or output bank.
The target must be independent and the link masks must describe valid groups.
Partial edits use the stored values for fields omitted from the request. After
the DSP ACK, the controller verifies the expected selected filter, the
unchanged opposite filter and the unchanged link bank. A mismatch or missing
readback closes the session for reconnection. When clearing bypass without
supplying a slope, the controller uses the session's remembered slope or falls
back to LR −48 dB/octave.

The existing FIR408 V0113P LAN API and shell crossover writes require a
confirmed independent output. The Controller reads the full output link
bank before and after the edit and confirms both stored filters and their
Q selectors. The browser's FIR crossover panel provides readback.

## Compact DSP crossover

On DSP204 and DSP206 V0104 and V0104P, `GET /api/v1/channels/{channelId}`
includes `crossover.highPass`, `crossover.lowPass` and
`crossover.lanWriteSupported` when confirmed crossover state is available.
Each filter has `frequencyHz`, `slope` and `bypass`. A bypassed filter
retains its frequency and has a null slope. A pass with unavailable or invalid
data is null. The LAN flag indicates operation support. The target's link
membership is checked at the time of each write.

The LAN endpoint `POST /api/v1/channels/{channelId}/crossover/hp` takes
`{"hz":1000,"slope":"LR24","bypass":false}` to make one complete high-pass
edit on an independent channel. Use `lp` for the low-pass filter. The
controller re-reads both passes and the selected bank's link words after
the DSP ACK. To enable a bypassed filter, supply an active slope and
`"bypass":false` in the same request. Over USB the crossover values are
read-only.

## OpenAPI

The bundled API description is available at:

`GET /api/v1/openapi.json`

[OpenAPI source](src/main/resources/openapi/dsp408-openapi.json)

## Example

```bash
curl -X POST http://localhost:8181/api/v1/channels/ina/gain \
  -H "Content-Type: application/json" \
  -d "{\"db\": -6.0}"
```

Use a registered ID for the equivalent request in managed mode:

```bash
curl -X POST http://localhost:8181/api/v1/dsps/main/channels/out2/gain \
  -H "Content-Type: application/json" \
  -d "{\"db\": 0.0}"
```

## JSON Presets

In the LAN browser, **Device settings → Configuration** exports the full parameter-block snapshot on
DSP408 V0104 or FIR408 V0113P. Under **Presets**, LAN connections also support native recall
of F00 and native user slots. DSP408 V0104 has U01–U20 and FIR408 V0113P has U01–U19.
Each user slot accepts a printable ASCII name of up to 14 bytes, including leading spaces.
The V0104 editor lists U20 for storage. Captured successful stores cover U01 and U19.
Loading and overwriting require confirmation. The browser sends the reviewed
control-state ETag with each operation. A stale revision returns HTTP 412.

On USB, **Presets** reads the active selection and the native directory from the processor.
The six DSP204/206/408 V0104 and V0104P profiles expose 20 user slots.
FIR408 V0113P and V0115P expose 19. The 4x4 Mini and Mini Pro V010 expose 30
and support Windows-1252 labels. Writes require a confirmed HID endpoint.
Recall and store verify the active selection and complete device configuration.

**Channel name** reads the current eight-byte label from the profile's mapped
blocks via `GET /channels/{channelId}/name`. Over LAN the browser sends
`POST /channels/{channelId}/name` with `name`, `previousName` and `If-Match`.
The server checks both the revision and previous name and confirms the new
label from fresh addressed replies. These paths use the usual `/api/v1` or
device-specific prefix.

Export the current FIR408 state, including all 32 raw parameter blocks:

```powershell
Invoke-WebRequest `
  -Uri "http://localhost:8181/api/v1/preset/export" `
  -OutFile ".\fir408-backup.json"
```

Store the complete active state in a native DSP user slot. For DSP408 V0104,
the response confirms the occupied directory entry and its name. The directory
reply contains slot metadata. It does not include the stored configuration.

```powershell
Invoke-RestMethod `
  -Method Post `
  -ContentType "application/json" `
  -Body '{"slot":"U01","name":"Live Setup"}' `
  -Uri "http://localhost:8181/api/v1/preset/store"
```

Recall it later with `POST /api/v1/preset/load` and body `{"slot":"U01"}`.
On DSP408 V0104 the Controller checks the active slot after the DSP acknowledges
the recall. The endpoint refreshes the settings cache before returning success.
FIR408 exposes no raw parameter-block write command, so the JSON export is a
portable audit/backup while exact restoration is delegated to the DSP's native
U01..U19 slots.

A complete JSON preset can be validated without changing the DSP:

```bash
curl -X POST \
  -H "Content-Type: application/json" \
  --data-binary "@preset.json" \
  http://localhost:8181/api/v1/dsps/fir408/preset/validate
```

Apply the same file:

```bash
curl -X POST \
  -H "Content-Type: application/json" \
  --data-binary "@preset.json" \
  http://localhost:8181/api/v1/dsps/fir408/preset/apply
```

Preset apply safety behavior:

- the complete document is validated before the first DSP write
- all four inputs and all eight outputs are muted first
- `unmuteAfterApply` is ignored by default
- `?unmuteSelected=true` explicitly enables marked channels after every other operation succeeds
- `?refresh=false` skips the final parameter-block scan
- if an operation fails, the server attempts to mute all twelve channels again

The document must contain exactly `ina..ind` and `out1..out8`. It supports
channel names, gain, phase, delay, FIR/IIR mode, zero to four matrix sources
with an independent crosspoint gain per source, HP/LP crossover and output
limiter settings. The legacy singular `route` field remains supported; use
`routes` for sums such as `InA + InB`.
Unknown DSP fields are rejected with HTTP 422 so that unsupported sections are
not silently ignored.

On FIR408, normal write endpoints are also checked against the protocol
library evidence before any network payload is sent. Unverified operations
return HTTP `409` with `error: "unsupported_operation"`. This applies equally
to direct HTTP calls, shell commands, Matrix commands and JSON preset
operations because the check is implemented in the shared controller.

The `/raw` endpoint deliberately bypasses this protection and is intended only
for explicit protocol diagnostics. The 4x4 Mini and Mini Pro USB profiles disable
this endpoint.

PowerShell example:

```powershell
Invoke-RestMethod `
  -Method Post `
  -ContentType "application/json" `
  -InFile .\preset.json `
  -Uri "http://localhost:8181/api/v1/dsps/fir408/preset/apply"
```

## Runtime meters

Read the last cached meter values:

```bash
curl http://localhost:8181/api/v1/meters
curl http://localhost:8181/api/v1/channels/out1/meter
```

The legacy meter POST returns the cached state while connected. The central
server poller owns fresh meter requests, so repeated HTTP calls do not issue
additional DSP requests. A disconnected DSP returns HTTP `409` with
`error: "dsp_not_connected"`; cached values remain available through the GET
endpoints above. This also applies to `/api/v1/dsps/{dspId}/meters/read`.

```bash
curl -X POST http://localhost:8181/api/v1/meters/read
```

Each meter channel contains the raw two-byte word, the third slot byte as
`aux`, the decoded `levelDb` value and the runtime `limiterActive` flag for
output channels. On DSP408 V0104 and V0104P, `aux` supplies the low transmitted
mantissa byte of the v1.05 editor's Float32 amplitude. `levelDb` and
`editorLevelDb` follow the editor's `20 × log10(amplitude)` formula and use
`-140 dB` for zero amplitude.
Invalid amplitudes produce a null level. Physical calibration on this model
remains open. FIR408 V0113P `levelDb` is calibrated against the internal
1 kHz sine with a `-60 dB` floor. Its `editorLevelDb` reports the original
editor scale. The editor's per-channel slot assignments are reported as
`editorChannelMappingConfirmed`. Independent mapping evidence is reported
as `channelMappingConfirmed`. FIR408 V0115P uses the editor scale for both fields, with
`-140 dB` for zero or the silence marker. Its clip boundaries come from
firmware emulation. Server Auto-Limit requires a profile with confirmed
physical meter calibration.

For both classic firmware identities, `clipActive` follows the firmware's CLIP boundaries. The
wire slots `35 3F 3B` on inputs and `B4 3F CE` on outputs contain possible
values on both sides of the threshold and return null. The GET meter
envelope includes `deviceVersion` when firmware identification is available.

For the classic DSP408 outputs, `outputDynamics.compressorActive` and the existing
`limiterActive` field report the raw mask bits from meter bytes 40 and 41.
The editor's compressor indicator also requires a nonzero ratio selector.
Its limiter indicator also requires a stored threshold word other than 220.
Both indicators and their combined overview are available in `outputDynamics`.
When a set bit depends on a missing or unconfirmed setting, its editor indicator is null.
The web view labels these levels as `dB (editor)` and displays active dynamics
indicators from fresh samples even if the level is unavailable. Its LIMIT
indicator follows the combined panel state.
V0104P support here covers metering and the configuration readbacks used to
qualify the output indicator.

The `4x4MINI V010` and `4x4MINIPRO V010` profiles return eight meter channels
over USB. `levelDb` and `editorLevelDb` use the unsigned Q27 digital editor
scale. The `FF FF FF` silence marker and a zero word report approximately
`-282.56 dB`. `globalInputSignal` and `globalInputClip` are shared across the
four inputs. The output compressor indicator requires a nonzero stored ratio
when its raw bit is active. Per-channel clipping and separate limiter activity
are unavailable. The settings cache reports `READ_ONLY` with `ready:false`.
Channel GETs include confirmed gain, mute and polarity on all eight channels
and delay on the four outputs. Output crossover GETs use the confirmed USB
startup or successful link-edit readback. Full cache refresh, raw commands and
presets are unavailable. Reconnect to reread settings without editing.
Use the [channel link guide](../../docs/CHANNEL-LINK-EDITOR.md) for the
checked USB operation supported independently of the settings cache.

Channel responses also expose `phaseInverted` and `delayMs` together with
independent `phaseConfirmedFromDevice`, `delayConfirmedFromDevice`, dirty-state
and last-update-source fields. On FIR408, phase is device-confirmed for all
twelve channels from the observed block map.

`GET /api/v1/state` includes `inputGates`, `inputCompressors`, `outputCompressors`
and `limiters`. On FIR408, the original GUI values and the live block dump
confirm the four input gates, four input compressors and eight output limiters.

On DSP408 V0104, the compressor endpoints support Out1 through Out8. Each
output has ratio, attack, release, knee and threshold settings. Reads return
cached values from parameter blocks. Writes send the five-word `0x30` command
and report the acknowledged payload. A later block read confirms the individual
stored values. The output DTO has its own per-field confirmation and source
information, as does the FIR408 input DTO.

## PEQ Q readback

For DSP408 V0104 and FIR408 V0113P, the decoded `q` in PEQ responses
is an estimate calculated from the raw selector. `qConfirmedFromDevice`
confirms the received selector, and readback records it in `lastQUpdateSource`.
Decimal Q writes use the firmware-specific selector encoding. A raw Q write
sends the supplied selector within the supported range.

## Parameter capabilities and write outcomes

`GET /api/v1/capabilities` returns the RAM-only catalog for gain, mute,
phase and delay on the selected device's physical channels. Each parameter
lists its value type, unit, limits, quantization, mapping evidence and
readback support. The [parameter API guide](../../docs/PARAMETER-API.md#discover-support)
lists which firmware and transport combinations expose these controls. An older
service provider returns unavailable capabilities.

`POST /api/v1/parameters/write` accepts one strict JSON object:

```json
{"channelId":"out1","parameter":"gain","value":-12.34,"verify":true}
```

`verify` defaults to `true` when omitted. Gain and delay require finite JSON
numbers; mute and phase require JSON booleans. Gain ranges from -60 to +12 dB,
with 0.5 dB steps through -20 dB and 0.1 dB steps above. Delay ranges from 0 to
680 ms with 1/96 ms resolution. Results expose both `requestedValue` and the
quantized `normalizedValue`. Unknown fields, nulls and incorrect value types
return HTTP 422 before the parameter service is invoked. Malformed JSON,
duplicate keys and trailing JSON values return HTTP 400.

With verification enabled, unsupported readback is rejected before sending.
The bundled FIR408 V0113P catalog confirms mute readback for all twelve
channels. DSP408 V0104 still uses inferred delay locations for InB and InC.
Use `verify:false` for ACK-only writes on supported DSP408 V0104 and FIR408
V0113P TCP parameters. Compact DSP writes always verify the setting and
link bank. On USB, the Controller requires verification and supports Out8
gain changes on FIR408 V0113P on Linux. Both endpoints also accept the
`/api/v1/dsps/{dspId}` prefix to address a specific DSP.

| Result | HTTP | Meaning |
| --- | --- | --- |
| `ACKNOWLEDGED` | 200 | The DSP acknowledged the write; no readback verification was requested. |
| `VERIFIED` | 200 | A fresh device readback matches the normalized value. |
| `REJECTED` | 409 / 422 / 503 | Disconnected or unsupported operation / invalid input / command admission overload; nothing was transmitted. |
| `UNCERTAIN` | 502 / 409 / 503 | Transport or readback failure / readback mismatch / readback overload after ACK; the write may have taken effect. |

Every runtime result includes a correlation `requestId`, target DSP/channel,
parameter, requested and normalized values, status, `acknowledged`, nullable
`transmitted`, optional `readback`, `errorCode`, `message` and completion time.
`transmitted: null` means sending may have occurred. Readback includes its block,
fresh receive revision and observation time. An ACK alone never produces
`VERIFIED`. Requests are not retried or rolled back automatically; request IDs
are not idempotency keys. Body validation and older providers retain the
standard HTTP error envelope. Existing v1 control response shapes are unchanged.

## Build

After the [pinned standalone build](../../README.md#build-and-test) installs
the wire protocol and USB HID bundle, run the HTTP module tests from `dsp408-parent`:

```bash
mvn -pl dsp408-http -am test
```

## Notes

This bundle does not authenticate requests. Put it behind a trusted network boundary or reverse proxy if exposing it beyond localhost/LAN.

## Direct USB processing

On a selected USB HID endpoint, DSP408 V0104 supports individual PEQ bands,
input gates, output compressors and output limiters. FIR408 V0113P supports
individual PEQ bands, input gates, input compressors and output limiters.
These operations use the firmware-specific field library. The Controller
identifies the HID peer before advertising `usbProcessingWritable`.

Read `GET /api/v1/dsps/{id}/usb-processing/{channel}/{operation}`. Use a lower-case
channel ID such as `ina` or `out8` and one of the operations in the table.
Each returned row contains its band number, an opaque revision, a `writable`
flag and the stored values. PEQ uses bands 1–8 on inputs and 1–9 on outputs.
Dynamics, output FIR/IIR mode and FIR generator readback use band 0.
For an output crossover, band 1 selects the high-pass and band 2 the low-pass.
Both passes share a revision and the edit preserves their stored Q selectors.

| Operation | Complete values object for one row |
| --- | --- |
| `peq` | `frequencyHz`, `q`, `gainDb`, `type` (filter index 0–8), `bypass` (0 or 1) |
| `crossover` | FIR408 output `frequencyHz`, `mode` (0 bypass, 1–20 firmware slope selector) |
| `fir-mode` | FIR408 output `mode` (0 IIR, 1 FIR). Activating FIR checks the shared 4096-tap budget. |
| `fir-generator` | Read-only FIR408 output generator type, window, cutoff frequencies and tap selector |
| `gate` | `thresholdDb`, `attackMs`, `releaseMs`, `holdMs` |
| `input-compressor` | `thresholdDb`, `ratio`, `attackMs`, `releaseMs`, `kneeDb`, `frequencyHz`, `type` (side-chain index 0–9) |
| `output-compressor` | `thresholdDb`, `ratio`, `attackMs`, `releaseMs`, `kneeDb` |
| `limiter` | `thresholdDb`, `attackMs`, `releaseMs`, `kneeDb`, and `ratio` on FIR408 |

POST the band's `band`, `revision` and edited `values` back to the same URL.
Send the exact strong ETag from that device's `/control-state` in `If-Match`.
The backend rereads the addressed parameter blocks and link masks, requires
an independent channel, sends one frame, and checks the acknowledged edit
against fresh blocks and link masks. The FIR input compressor preserves its
stored side-chain context byte. After an uncertain write, reread the settings
before submitting another edit. USB processing writes were tested with
simulated HID reports on both firmware profiles.
