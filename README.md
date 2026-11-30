# Open DSP408 Controller

Java 21 controller for t.racks DSP204, DSP206, DSP408, FIR408, 4x4 Mini and
4x4 Mini Pro processors. It runs on Apache Karaf and provides an HTTP/JSON
API, an optional browser interface, a Karaf shell and a Matrix integration.
The server connects to the DSP by TCP or USB HID, depending on the firmware.
The 4x4 Mini and 4x4 Mini Pro with V010 firmware connect by USB HID to the
machine running the Controller.

## Optional chat and MCP

Open **Assistant** on the connected console, enter your OpenAI API key, and select **Start chat**. Ask about the device or review a proposed crossover change before applying it. To share the console with an external MCP client or use a key saved on the companion computer, open **Assistant settings → External MCP connection**. [Companion and MCP setup](https://github.com/DoctorRemoteControl/dsp408-console-ui/blob/main/docs/assistant.md)

## Get started

| If you want to… | Start here |
| --- | --- |
| Run a server on Linux | [Install the packaged server and configure systemd](docs/SERVER-INSTALLATION.md) |
| Use a phone or desktop browser | [Enable the LAN controller and open `/app/`](docs/MOBILE-LAN-APP.md#install-and-connect) |
| Use the API | [Register a TCP or USB device and connect](docs/HEADLESS-SERVER.md#register-and-operate-devices) |
| Add the controller to an existing Karaf installation | [Install the Karaf features](dsp408-parent/README.md#quick-start-with-karaf) |
| Build and test the source | [Build and test](#build-and-test) |

Once the server is running, check its HTTP listener and list configured devices.
These requests work before you attach or register a DSP.

```sh
api=http://localhost:8181/api/v1
curl --fail-with-body "$api/health"
curl --fail-with-body "$api/dsps"
```

The packaged server starts with an empty device registry. After registering and
connecting a device, replace `main` in the example with its registered ID. Read
its capabilities before a write and use the meters endpoint to inspect live
values from the server cache.

```sh
curl --fail-with-body "$api/dsps/main/capabilities"
curl --fail-with-body "$api/dsps/main/meters"
```

### Monitor multiple DSPs

Register and connect each processor in **Manage devices**. The console's
device overview displays input and output peaks from the cache of each
connected DSP. Select a device in the overview to open its settings, presets
and Assistant. The other connections keep running and stay independently
addressable through `/api/v1/dsps/{dspId}`.

### Connect a 4x4 Mini or Mini Pro

Plug the processor into the Controller host. In the managed browser interface,
open **Device connection → Manage devices**, register the USB target, then select **Connect**. For API setup,
register it with `transport: "usb"` and leave the library on `auto`.
See [USB host setup and selectors](dsp408-parent/dsp408-runtime/README.md#direct-usb-on-linux-and-windows)
and [API registration](docs/HEADLESS-SERVER.md#register-and-operate-devices).

Both models expose live meters and stored settings for four inputs and four
outputs, plus output crossover and channel link readback. On a verified
Linux HID endpoint, **Channel links** also supports creating and dissolving
groups with readback. The settings cache stays `READ_ONLY`. Channel views
show verified values after a successful link edit. Reconnect to reread settings
without editing. [Channel link guide](docs/CHANNEL-LINK-EDITOR.md)

**Presets** lists the active preset and user slots over USB. A confirmed HID endpoint
also supports recall and store for the firmware below. DSP204/206/408 V0104 and V0104P
have 20 user slots, FIR408 V0113P and V0115P have 19, and the two Mini models have 30.
[Preset API](dsp408-parent/dsp408-http/README.md#json-presets)

## Firmware profiles

| Device identity | TCP | USB HID |
| --- | --- | --- |
| `DSP408 V0104` | Live meters, settings reads, firmware-gated writes and checked link edits | Live meters, settings reads, link readback and checked PEQ, input gate, output compressor and limiter edits |
| `DSP408 V0104P` | Live meters, crossover, dynamics and test-tone readback, and checked link edits | Live meters and readback for crossover, dynamics, test tone and links |
| DSP204 and DSP206 V0104 / V0104P | Live meters, restricted settings reads and checked edits for supported controls, including channel links | Live meters and reads for crossover and channel links |
| `FIR408 V0113P` | Live meters, settings reads, firmware-gated writes and link readback | Live meters, settings reads, link readback and checked PEQ, input gate, input compressor, output limiter, HP/LP crossover and FIR/IIR output mode edits, plus FIR generator readback. Linux also supports verified gain on independent InA–InD and Out1–Out8 channels. |
| `FIR408 V0115P` | Editor-scale meters, channel link reads and checked link group edits. Link edits have their own firmware gate. | Editor-scale meters and channel link reads |
| `4x4MINI V010` and `4x4MINIPRO V010` | USB HID connection required | Live meters, stored channel settings, output crossover and link readback. A verified Linux HID endpoint also supports creating and dissolving channel link groups with readback. |

The cache phase is `METER_ONLY` on DSP204/206 V0104/V0104P and DSP408 V0104P.
Supported controls remain available in this phase.

The operation references give the firmware, readback and editing rules for
[gain, mute, phase and delay](docs/PARAMETER-API.md#discover-support),
[channel links](docs/CHANNEL-LINK-EDITOR.md),
[classic and FIR crossover](dsp408-parent/dsp408-http/README.md#dsp408-crossover-readback),
[compact crossover](dsp408-parent/dsp408-http/README.md#compact-dsp-crossover)
and [live meters](dsp408-parent/dsp408-http/README.md#runtime-meters).
For compact DSPs, see also [parametric EQ](dsp408-parent/dsp408-http/README.md#compact-dsp-parametric-eq),
[the routing matrix](dsp408-parent/dsp408-http/README.md#compact-dsp-matrix),
[dynamics](dsp408-parent/dsp408-http/README.md#compact-dsp-dynamics) and
[test tone](dsp408-parent/dsp408-http/README.md#dsp-test-tone).
[Presets and channel labels](dsp408-parent/dsp408-http/README.md#json-presets)
have separate capability flags.

The [hardware validation log](docs/HARDWARE-VALIDATION.md) records the tested
firmware, transport and operations. It includes physical FIR408 V0113P TCP
tests, DSP408 V0104 and FIR408 V0113P Linux USB reads and a reversible FIR408
V0113P Out8 gain change over Linux USB. Mini USB support was checked against
firmware replies offline. Native Windows operation with an attached DSP
remains unverified.

## Build and test

Use Java 21, Maven, Git, Bash and Python 3. This checkout builds against the
source commit of the companion protocol repository recorded in
[`ci/protocol-revision`](ci/protocol-revision).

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

The HTTP module's Maven tests verify the bundled console against its SHA-256 manifest.
Edit shared screens and translations in `DoctorRemoteControl/dsp408-console-ui/web/`.
The Controller owns the Java API adapter and device registry. [Update the packaged UI](docs/MOBILE-LAN-APP.md#update-the-packaged-ui)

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
with fake DSPs. Run these integration checks locally after `ci/verify.sh`.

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
- [Create, dissolve or resume a channel link group](docs/CHANNEL-LINK-EDITOR.md)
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

## License

The Controller project is available under the [MIT License](LICENSE).
Bundled dependencies retain their respective licenses and notices.
