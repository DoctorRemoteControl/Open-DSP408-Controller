# FIR408 Library Trust Audit

This audit records checks on `FIR408 V0113P` as of 2026-11-27.

## Controller readback rules

The Controller uses a FIR408 storage location as device confirmation only
when its library status includes `observed`, `confirmed` or `verified`.
Statuses that also include `predicted`, `inferred`, `derived`, `partial`,
`unknown`, `absent` or `unsupported` are ineligible.

This rule prevents a complete block scan from overwriting sent values with
assumed device data. It applies to the FIR408 library.

## Write restrictions for normal APIs

HTTP, shell, Matrix and JSON presets use the same centralized write check.
An unconfirmed FIR408 write is rejected before transmission. HTTP returns
`409 unsupported_operation`. The shell and Matrix report `Unsupported`.

| Operation | Supported channels |
| --- | --- |
| Phase | InA–InD, Out1–Out8 |
| Output PEQ | Out1–Out8 |
| Input PEQ | InA–InD |
| Input GEQ | Unavailable on FIR408 |
| Input gate | InA–InD |
| IIR crossover HP/LP | Out1–Out8 |
| Input compressor | InA–InD |
| FIR/IIR processing mode | Out1–Out8 |
| FIR generator | Out1, Out2 and Out8 |
| External FIR upload | InA, InB, Out1 and Out8 |

The current FIR408 output crossover command format was observed on Out1 and
Out8. The output selector is linear and follows the confirmed gain, mute,
matrix and PEQ commands. All eight outputs are available. The Controller
preserves the stored Q byte during a write and then checks both output
filters. Marker tests cover the FIR/IIR mode command on all eight outputs.
Input crossover writes remain disabled. Their short command format comes
from DSP408 captures, and the FIR408 editor places the input filters outside
its visible control area.

The low-level Java `DspClient` reads the current PEQ band and its bypass bit on TCP and USB
before applying a single-field edit. The output-band setter that omits
bypass also preserves the stored bit. After the DSP acknowledges a change,
the client checks all affected blocks and the channel links. This path
supports independent FIR408 V0113P and DSP408 V0104 channels.

The raw command remains available for protocol investigation. It bypasses
the write check and is intended for diagnostics.

The HTTP gain handler matches the exact path `/channels/{channelId}/gain`.
Nested PEQ and GEQ gain endpoints have their own handlers.

## Confirmed readback

| Operation | Scope | Evidence |
| --- | --- | --- |
| Gain | InA–InD, Out1–Out8 | Live marker test and complete 32-block scan |
| Mute | All 12 channels on recognized FIR408 V0113P | Single bit change and two matching restoration dumps per channel |
| Phase | InA–InD, Out1–Out8 | Per-channel 0°/180°/0° markers and three complete 32-block dumps |
| Delay | All 12 channels | Controlled write and read differences |
| Matrix routing | Out1–Out8 | Observed all output masks |
| Matrix crosspoint gain | 32 crosspoints | Difference between complete dumps |
| Output crossover | Out1–Out8 | Original editor values checked against a complete live dump, including active slopes and bypass |
| Output PEQ | Out1–Out8 | Values, filter types and bypass bits checked against the original editor and live dump |
| Input PEQ | InA–InD | Distinct field markers on InA and InD, editor values checked against the dump on InB and InC, and bypass checked on every band |
| Input gate | InA–InD | Markers for all fields on InA and InD, attack markers and editor values checked against the dump on InB and InC |
| Input compressor | InA–InD | Complete records checked against the original editor |
| Limiter parameters | Out1–Out8 | Complete min/max write and read differences |
| Runtime meters | Physical payload and dB calibration | FIR408 LAN measurements |
| Runtime limiter status | Out1–Out8 bitmask | Editor indicator mapping checked in emulation |

## Unconfirmed readback

| Operation | Evidence | Behavior |
| --- | --- | --- |
| Test tone source and sine frequency | FIR408 uses the classic DSP408 block `0x1C` locations for the InA and InB PEQ bypass masks. The captured switch to sine left the block unchanged. | The Controller provides no block decoder for FIR408 test tone. The `0x39` write frames are documented. |
| Input GEQ | The library marks it unavailable on FIR408. | The decoder yields no values and the write is blocked. |
| Historical output compressor | The FIR408 compressors are on InA–InD. The earlier address hypothesis overlaps output PEQ. | The library marks the old mapping as `stale` and the Controller skips it. |
| Input crossover | Locations were inferred from DSP408 or channel stride. | The Controller supplies no device confirmation. |
| Slope of a bypassed crossover | The two bytes after the active filter modes hold Q selectors. | Frequency and bypass are readable. A remembered slope remains unconfirmed. With no remembered selection, the value is `null`. |
| Output PEQ default filter types | The baseline only predicts these defaults. | Partial writes have no fallback to these defaults. |

## Meter evidence

The LAN measurements establish the physical `0x40` reply and empirical
Controller level scale. The v1.12 editor maps the twelve slots to InA–InD
followed by Out1–Out8. The low four bits at payload offset 40 supply the
input compressor and limit indicators, gated by the stored ratio. This byte
stayed `00` through the captured CLIP transitions on all four inputs.
Offset 41 holds the eight output limiter bits. The editor checks the ratio
and threshold control positions before displaying its indicators. The bit
mapping comes from editor and emulator testing. Individual physical testing
of the eight limiter indicators remains open. Bytes 42 through 45 feed the
editor's DSP load display. The unit of the raw firmware value remains unknown.

For `FIR408 V0113P`, the Controller evaluates the measured per-channel CLIP
boundaries from the packed Float32 meter slots. HTTP returns `clipActive:null`
when the slot value lies between the observed OFF and ON bounds.
`clipThresholdConfirmed` indicates that measurements are available. Before
Java receives the firmware identity, it uses the earlier estimate for InA
and InB.

The HTTP API exposes separate flags for the available evidence.

- `levelConfirmedFromDevice` means the runtime received a real meter payload.
- `channelMappingConfirmed` means the library marks the meter slot mapping as confirmed.
- `levelCalibrationConfirmed` means the raw-to-dB model was measured on FIR408.
- `limiterMappingConfirmed` means the library marks the limiter bit mapping as confirmed.

## FIR upload and filter values

For an external FIR upload, the Controller sets the name with `0x5B`, sends
the `0x4E` coefficient blocks in ascending order, and clears input bypass
with `0x4F`. After the ACKs it checks the file name, tap count and input
bypass or output filter type. For 512 taps it also checks every coefficient
word via `0x56` on InA, InB and Out8. On Out1 it verifies metadata. The
archived Out1 samples for external uploads end before the start window 630.
These checks verify the stored state.

The v1.12 form resource establishes Bartlett (`0x01`) and Hanning (`0x02`).
The Controller accepts both names and keeps the earlier aliases. On FIR408
V0113P it displays the nominal PEQ Q for each of the 101 selectors.
Text entry uses the editor’s logarithmic inverse. Every displayed Q selects
its original raw value when entered again.

See the [FIR408 catalog audit in DSP408 Raider](https://github.com/DoctorRemoteControl/DSP408-Raider/blob/main/docs/FIR408-LIBRARY-AUDIT.md)
for catalog evidence and firmware limits.

## Phase verification

The Raider verifier `Fir408PhaseReadVerifier` wrote `0° -> 180° -> 0°` on
each of the twelve channels and read all blocks `0x00..0x1F` at each step.
Exactly one byte changed per channel. The stored `u16le` values followed
`0 -> 1 -> 0` and each restoration dump matched its 0° dump byte for byte.
The complete final state also matched the baseline dump.

Eleven of the twelve locations inherited from the baseline DSP408 library
were incorrect for FIR408. Out2 happened to use the same location. The API
reports separate `ConfirmedFromDevice`, `Dirty` and `lastUpdateSource`
fields for phase and delay.

## Gate verification

The Raider verifier `Fir408GateReadVerifier` set each of the four gate fields
on InA and InD to a distinct marker far from the original value, one at a
time, then immediately restored the complete original tuple. It read every
block in `0x00..0x1F` before and after each step. Attack, release and hold
changed both bytes of the stored `u16le`. The valid threshold range stays
below 256, so only its low byte changed.

| Input | Block | Attack offset | Release offset | Hold offset | Threshold offset |
| --- | --- | ---: | ---: | ---: | ---: |
| InA | `00` | 29 | 31 | 33 | 35 |
| InD | `08` | 43 | 45 | 47 | 49 |

All eight marker runs restored the exact bytes and the complete final dump
matched the baseline. The inherited InD positions were incorrect. The
subsequent original editor readings for InB and InC matched the locations
calculated from a 138-byte stride. The 26 November hardware test independently
confirmed the attack locations with reversible markers. HTTP `state` returns
all four inputs as confirmed `inputGates`. Shell and Matrix `state` use the
same core state.

## Open verification work

1. Test the twelve meter slots and eight output limiter indicators individually
   with distinguishable signals on the DSP.
2. Confirm each input crossover before enabling its normal write path.
3. Verify more FIR uploads through readback and measure the active audio path
   when input bypass changes.
4. Check whether the editor stores a bypassed crossover's remembered slope
   outside the ordinary settings dump.
