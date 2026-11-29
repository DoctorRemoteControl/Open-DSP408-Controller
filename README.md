# open-DSP-408

Java 21 / OSGi controller for t.racks DSP 204, DSP 206, DSP 408, FIR408, 4x4 Mini
and 4x4 Mini Pro. The Maven
reactor is in [`dsp408-parent`](dsp408-parent/README.md); it contains the core
protocol client, runtime service, shell, HTTP API, Matrix integration and Karaf
features.

Use the [headless Java server](docs/HEADLESS-SERVER.md) to register and control
multiple DSPs through its persistent HTTP API. The server runs without a display
or browser. The [mobile LAN controller](docs/MOBILE-LAN-APP.md) is optional.

The server connects to processors over TCP or [USB HID](dsp408-parent/dsp408-runtime/README.md#direct-usb-on-linux-and-windows).
On Linux and Windows, USB reads the operations listed for the connected firmware.
On Linux, FIR408 V0113P also supports verified Out8 gain changes over USB.
See the [hardware validation](docs/HARDWARE-VALIDATION.md#direct-usb-bench-checks-2026-11-27)
for the scope of the physical tests.

## Firmware profiles

| Identity | TCP | USB HID |
| --- | --- | --- |
| `DSP408 V0104` | Live meters and firmware-gated settings reads and writes | Live meters and settings reads |
| `FIR408 V0113P` | Live meters and firmware-gated settings reads and writes | Live meters and settings reads |
| DSP204 and DSP206 V0104 / V0104P | Live meters and crossover reads. Checked crossover edits on independent channels. | Live meters and crossover reads |
| `DSP408 V0104P` | Live meters and read-only crossover, dynamics and test tone | Live meters and read-only crossover, dynamics and test tone |
| `4x4MINI V010` and `4x4MINIPRO V010` | Unavailable | Live meters, stored channel settings and checked link edits |

The controller selects its catalog from the device identity.
[DSP408 V0104](dsp408-parent/docs/protocol-spec/DspLib-408.json) parameter
readback uses 29 blocks through `0x1C`, ending in 48 data bytes.
[FIR408 V0113P](dsp408-parent/docs/protocol-spec/DspLib-408-fir.json) uses
32 blocks through `0x1F`, ending in six data bytes. The preceding blocks carry
50 bytes on both profiles. For DSP408 V0104, a complete matrix
gain word above 280 is unknown and unconfirmed, and the read source retains
the raw value. Use the [capabilities API](docs/PARAMETER-API.md) to check
which parameters can be written on the connected device.

For the restricted profiles, the Controller shows the physical inputs and
outputs and reads the model's output ratio and limiter threshold blocks on
connection for the front-panel LIMIT indicators. On DSP204 and DSP206, the channel API includes
the read-back high-pass and low-pass frequencies, slopes and bypass states.
The settings cache reports `METER_ONLY` for these restricted sessions.
On DSP204 and DSP206 over TCP, Gain, Mute and Delay are available on the
physical channels only. Each write requires an independent target and
verifies the stored setting and every link word in the selected bank after
the ACK. Phase and full settings operations are unavailable on these
profiles. Reconnect to refresh the stored values and LIMIT settings. These
profiles have been verified offline against firmware replies.

The 4x4 Mini and Mini Pro USB profiles expose four inputs and four outputs.
The Controller reads gain, mute and polarity for every channel, plus output
delay and crossover settings, on connection. Live meters use the device's
digital editor scale and expose the shared input signal and clip indicators and
the per-output compressor indicator. The settings cache reports `READ_ONLY`.
Open **Channel links** in the browser to review, apply or resume a checked
link edit. These profiles have been verified offline against firmware replies.
[Mini USB meter and settings API](dsp408-parent/dsp408-http/README.md#runtime-meters) ·
[Link editing](dsp408-parent/dsp408-http/README.md#dsp408-channel-links)

On DSP204 and DSP206 over TCP, the browser, shell crossover actions and
`POST /api/v1/channels/{channelId}/crossover/hp` or `/lp` support checked
edits. Each edit compares both stored filters with the last confirmed
settings and checks the selected bank's link masks before sending. The target
must be independent. The Controller checks both filters and every link mask
again after the ACK. Set an active slope and clear bypass in one edit when
enabling a bypassed filter. See the [HTTP request and readback](dsp408-parent/dsp408-http/README.md#compact-dsp-crossover).

On DSP204 and DSP206 V0104/V0104P over TCP, the browser's **Parametric EQ**
section and the individual PEQ HTTP and shell actions read and edit the eight
input bands or nine output bands of each physical channel. Each edit requires
an independent target and verifies the complete channel, bypass masks and link
bank after the ACK. [PEQ requests and readback](dsp408-parent/dsp408-http/README.md#compact-dsp-parametric-eq)

On DSP204 and DSP206 V0104/V0104P over TCP, each output card's **Routing
matrix** section and the matrix API and shell actions read and edit its InA
and InB routes and mix gains. The Controller verifies the full row and the output bank's
link words after each ACK. [Matrix requests and readback](dsp408-parent/dsp408-http/README.md#compact-dsp-matrix)

On DSP204 and DSP206 V0104/V0104P over TCP, the **Dynamics** section on
each physical channel card exposes the input gate or the output compressor
and limiter. The same controls are available through the API and shell.
Edits require an independent channel and verified full-record readback.
[Dynamics controls and readback](dsp408-parent/dsp408-http/README.md#compact-dsp-dynamics)

Open **Crossover** on a channel to read both filters. DSP408 V0104 and
DSP204/206 V0104 or V0104P support LAN edits on independent physical channels.
The editor checks the current group before editing. The Controller checks both
filters and every link word in the bank before and after the write. **Channel
links** shows the freshly read owners and members, including on DSP408 V0104P
and FIR408 V0113P/V0115P. USB, DSP408 V0104P and FIR408 V0113P output
crossovers are read-only in the browser. **Compare output
crossovers** reads the physical outputs and lets you choose the rows to display.
[Crossover and link readback](dsp408-parent/dsp408-http/README.md#dsp408-crossover-readback)

On **DSP204, DSP206 and DSP408 V0104/V0104P** and **FIR408 V0115P** over LAN, **Channel links**
also creates and dissolves groups after a preview. Creating a group copies
the lowest channel's processing settings to its new members, including FIR
coefficients on the FIR408. Dissolving keeps each member's current settings.
[Link editor and API](dsp408-parent/dsp408-http/README.md#dsp408-channel-links)

On recognized DSP408 V0104 and FIR408 V0113P processors, **Presets** exports
a JSON snapshot. Over LAN it can recall F00 or U01–U19 and store into U01–U19.
**Channel name** reads the device label and verifies a rename over LAN.
[Preset and channel operations](dsp408-parent/dsp408-http/README.md#json-presets)

On **DSP408 V0104P**, the dynamics panel and individual API reads show the
four input gates and eight output compressors and limiters. Individual
dynamics queries read fresh settings. The profile keeps the `METER_ONLY`
cache phase and rejects settings writes. The original ARM firmware
confirmed the configuration positions and replies in emulation.

The browser's **Test tone** panel reads the global source and stored sine
frequency on DSP408 V0104 and V0104P over LAN and USB and on DSP204 and DSP206
V0104/V0104P over LAN. On DSP408 V0104 and both compact models, a LAN change
requires a DSP acknowledgment and readback of both stored words. **Analog
input** switches the generator off.
[Test-tone controls and API](dsp408-parent/dsp408-http/README.md#dsp-test-tone)

## Install a server

Use the [server archive and systemd instructions](docs/SERVER-INSTALLATION.md)
for an offline-installable Java server with persistent state, updates and rollback.
Successful CI runs provide tar.gz/ZIP build artifacts with source provenance and
checksums. No source build or browser runtime is needed on the installed host.

## Build and test

Use Java 21, Maven, Git, Bash and Python 3. This checkout builds against the
source commit of the companion protocol repository recorded in
[`ci/protocol-revision`](ci/protocol-revision):

```sh
git clone https://github.com/DoctorRemoteControl/dsp408-protocol.git ../dsp408-protocol
git -C ../dsp408-protocol checkout --detach "$(cat ci/protocol-revision)"
python3 ci/test_verify.py
MAVEN_OPTS="-Dmaven.repo.local=/absolute/path/to/fresh-maven-repository" bash ci/verify.sh
```

The script builds and installs the wire protocol, its USB HID bundle and the
Controller modules. It checks the full pinned protocol SHA and confirms that
the checkout contains the USB HID module before starting Maven.
Set `DSP408_PROTOCOL_DIR` when the protocol checkout is elsewhere. The Maven
repository path should be outside both source checkouts. The default LAN build
uses the companion source and Maven Central dependencies. A normal local build
can omit `MAVEN_OPTS` to use Maven's default repository.

Each Controller bundle manifest records `DSP408-Source-Revision`,
`DSP408-Source-Dirty`, `DSP408-Protocol-Revision` and `DSP408-Protocol-Dirty`.
The script derives full revisions and dirty states from the actual checkouts,
including tracked and untracked changes. A Controller source archive without Git
metadata records `unknown`; the protocol requires Git metadata to verify its pin.
Direct Maven builds default all four fields to `unknown`; they do not claim a
clean source revision. Dirty builds identify a commit with local modifications,
not a reproducible committed snapshot.

[GitHub Actions](.github/workflows/verify.yml) uses Java 21, commit-pinned actions,
a read-only token, the pinned public protocol source and a fresh Maven repository.
After unit verification it checks the read-only command guard, runs 100 loopback
connection and fault cycles, and exercises the packaged bundles in a fresh Karaf
with fake DSPs. To run those integration checks locally after `ci/verify.sh`:

```sh
python3 -m unittest discover -s integration -p 'test_*.py'
python3 integration/connection_stress.py --cycles 100 \
  --maven-repo /absolute/path/to/fresh-maven-repository \
  --state-dir /absolute/path/to/fresh-connection-test-state
python3 integration/karaf-smoke.py \
  --maven-repo /absolute/path/to/fresh-maven-repository \
  --state-dir /absolute/path/to/fresh-karaf-test-state
```

See [Karaf integration](docs/KARAF-INTEGRATION.md) for the runtime checks and
evidence. Maven verification and this CI integration use simulated devices.

## Documentation

- [Install, update and run a service](docs/SERVER-INSTALLATION.md)
- [Headless server and device registry](docs/HEADLESS-SERVER.md)
- [Optional hosted backend and outgoing bridge](docs/CLOUD-BACKEND.md)
- [Live updates and conditional writes](docs/LIVE-UPDATES.md)
- [Mobile LAN controller](docs/MOBILE-LAN-APP.md)
- [Control latency and network-fault evidence](docs/LATENCY-VALIDATION.md)
- [Firmware-aware parameter API](docs/PARAMETER-API.md)
- [Queue capacity and overload](docs/QUEUE-OVERLOAD.md)
- [Hardware validation](docs/HARDWARE-VALIDATION.md)
- [Controller setup and commands](dsp408-parent/README.md)
- [Connection lifecycle and failure handling](dsp408-parent/docs/CONNECTION-LIFECYCLE.md)
- [HTTP API](dsp408-parent/dsp408-http/README.md)
- [Runtime configuration](dsp408-parent/dsp408-runtime/README.md)
- [Protocol evidence and field libraries](dsp408-parent/docs/protocol-spec/README.md)

Managed server mode starts with no devices; static compatibility mode defaults
to `192.168.0.166:9761`. Build artifacts are
independent from an installed Karaf instance; a successful build does not
identify or replace the bundles currently loaded there.

## License

The Controller project is available under the [MIT License](LICENSE).
Bundled dependencies retain their respective licenses and notices.
