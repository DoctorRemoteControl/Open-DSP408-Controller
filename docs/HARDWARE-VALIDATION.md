# Hardware validation

The physical harness tests bootstrap, fresh block reads, meter traffic and
repeated connections on a FIR408 V0113P over TCP. The
[Linux USB bench checks](#direct-usb-bench-checks-2026-11-27) cover FIR408 V0113P
and DSP408 V0104 separately. Mini and Mini Pro USB support was checked
offline against firmware replies.

## Run

Build the Controller and pinned protocol first, then select an explicit target:

```sh
python3 integration/live_readonly.py --host "$DSP_HOST" \
  --duration-seconds 1800 --reconnect-seconds 300 \
  --output /absolute/path/to/new-validation-state
```

Set `DSP_HOST` to the address of your test device. Use a new output directory
outside the source checkout. `--duration-seconds 0`
performs bootstrap and two complete configuration dumps without a meter soak.
The tool copies the tested JARs before launching Java, so another build cannot
replace its running artifact inputs. Pass `--maven-repo` if the Jackson JARs are
in a separate Maven repository. Java21, Maven-built core/protocol artifacts and
Python3 are required.

The target must have no other controlling application connected during this
single-client test. A configuration difference fails validation; it is never
written back automatically.

## Wire contract

An owned loopback proxy buffers and validates every outgoing frame before it
reaches the target. Its exact allowlist permits only the observed handshake,
startup status/metadata, known FIR startup windows, parameter/preset-name reads,
meters and keepalive. Audio controls, preset recall/store, PIN login, FIR writes
and unknown request layouts are rejected. Checksums and declared lengths are
validated. The proxy is an allowlisting test tool, not a general protocol proxy.

The Java worker reads all 32 configuration blocks before/after and periodically
during the run. It compares exact bytes and records their concatenated SHA-256.
Every five minutes by default it reconnects and compares a fresh full dump.
Resource samples include heap usage and DSP thread count. Heap allocation can
rise between garbage collections; a rising sample alone does not prove a leak.

Output includes `before.json`, `after.json`, `result.json`, `resources.json`,
`wire.ndjson`, `artifacts.json` and `guard-report.json`. The guard records command
counts, matching-response latency percentiles, errors and cleanup state. The
worker/proxy stop on completion or interruption. Keep these artifacts alongside
the source revision when reporting a device problem.

## Initial measured check, 2026-11-01

The connected device identified itself as **FIR408 V0113P**. Bootstrap plus two
full 32-block dumps produced 100 outgoing and 100 incoming frames, with no guard
errors. Median matching response was 55.693 ms, p95 was 66.213 ms and maximum
was 93.043 ms. Both configuration dumps matched byte for byte, and the check
used read-only commands.

## Completed duration run

The stability build ran for **1802.945 seconds** (30 minutes), making **6688 meter
requests** and **five reconnects**, with **zero missing meter samples**. All 32
blocks remained byte-for-byte identical across the periodic and final dumps.
The guard recorded 8056 requests and 8058 responses; the two extra incoming frames
were the initial device-address/session-ready announcements. Every request had
a matching response, and no command outside the exact read-only allowlist passed.

| Matching-response latency | Measured |
| --- | ---: |
| Median | 56.085 ms |
| p95 | 63.077 ms |
| p99 | 70.152 ms |
| Maximum | 107.337 ms |

All 58 resource samples showed exactly three DSP threads and nine JVM threads.
Heap usage ranged from about 4 MB to 600 MB between collections; later samples
returned to about 29 MB. These are allocation/GC observations, not a proof that
all workloads are free of memory leaks. The process and owned sockets stopped.

## Final product build

The standalone stability build passed a separate **61.892-second** hardware
run with 199 meter requests,
one reconnect, 367 requests and 369 responses, zero missed samples, and the same
32-block configuration digest. Median response 56.201 ms; p95 66.684 ms; maximum
99.172 ms. The final proxy reported zero live threads and open sockets; its Java
process stopped. This test covered read-only operations on one FIR408 V0113P
and one host/network path.

## Parameter API readback check, 2026-11-01

The parameter API build was checked directly against the connected FIR408
V0113P through the same read-only guard. The catalog at the time
reported 48 parameter descriptors. All **38 supported readbacks** completed
with fresh receive revisions; the **10 inferred FIR mute mappings** rejected
readback before sending. Two complete 32-block snapshots and every intervening
received parameter block agreed byte-for-byte.

The check took **8.304 seconds**, with **138 outgoing requests**, **140 incoming
frames** and **138 matching responses**. Median response was 56.807 ms, p95
66.401 ms and maximum 102.162 ms. The guard recorded no errors, no open owned
sockets and no remaining proxy threads; Java stopped. No control, preset or
firmware write passed the guard.

This checks actual-device identity, block freshness, readback execution and
configuration preservation. A stable read value alone does not independently
establish its physical meaning or validate an audio write. The supported
location evidence remains the captured protocol evidence; new write-result
failure paths are exercised by controlled loopback peers.

The older Raider meter emulator is not used as a reference for the physical
FIR408 or to authorize mappings. It advertises DSP408 V0104, supplies static
metadata/block responses and does not handle gain/mute/phase/delay control
writes. The new Karaf test peer is likewise a bounded software fixture, not a
complete hardware model. Its results are explicitly separate from this live
read-only check.

## Direct USB bench checks, 2026-11-27

On Linux, the Controller read all 32 configuration blocks and two successive
samples for all twelve meter channels from a FIR408 V0113P over USB. It also
read all 29 configuration blocks and two successive samples for all twelve
meter channels from a DSP408 V0104 over USB. Those Controller checks used
initialization and read commands.

A separate FIR408 V0113P USB exchange changed Out8 gain from 0.0 dB to
−0.5 dB and restored 0.0 dB. Both writes received an ACK and a fresh gain
readback. After restoration, all 32 configuration block payloads matched the
baseline byte-for-byte. The evidence covers that gain operation on that
firmware and transport.

The Windows native library loaded and enumerated interfaces in a Wine smoke
test. Identification, settings reads and metering with attached hardware on
native Windows remain unverified.
