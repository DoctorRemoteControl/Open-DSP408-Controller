# open-DSP-408

Java 21 / OSGi controller for t.racks DSP 408 and FIR408 processors. The Maven
reactor is in [`dsp408-parent`](dsp408-parent/README.md); it contains the core
protocol client, runtime service, shell, HTTP API, Matrix integration and Karaf
features.

Use the [headless Java server](docs/HEADLESS-SERVER.md) to register and control
multiple DSPs through its persistent HTTP API. The server runs without a display
or browser. The [mobile LAN controller](docs/MOBILE-LAN-APP.md) is optional.

The server connects to processors over TCP or [USB HID](dsp408-parent/dsp408-runtime/README.md#direct-usb-on-linux-and-windows).
USB supports identification, settings reads and meters on Linux and Windows.
On Linux, FIR408 V0113P also supports verified Out8 gain changes over USB.
See the [hardware validation](docs/HARDWARE-VALIDATION.md#direct-usb-bench-checks-2026-11-27)
for the scope of the physical tests.

## Firmware profiles

| Identity | Runtime catalog | Configuration readback |
| --- | --- | --- |
| `DSP408 V0104` | [DspLib-408.json](dsp408-parent/docs/protocol-spec/DspLib-408.json) | 29 blocks through `0x1C`, final data length 48 bytes |
| `FIR408 V0113P` | [DspLib-408-fir.json](dsp408-parent/docs/protocol-spec/DspLib-408-fir.json) | 32 blocks through `0x1F`, final data length six bytes |

The controller selects its catalog from the device identity. The preceding
blocks carry 50 data bytes on both profiles. For V0104, a complete matrix
gain word above 280 is unknown and unconfirmed, and the read source retains
the raw value. Use the [capabilities API](docs/PARAMETER-API.md) to check
which parameters can be written on the connected device.

DSP204 and DSP206 V0104 and V0104P, and DSP408 V0104P, have read-only
meter sessions over TCP or USB with the ordinary DSP library.
The Controller shows the physical inputs and outputs and reads the
model's output ratio and limiter threshold blocks on connection for
the front-panel LIMIT indicators. The settings cache reports
`METER_ONLY` and all configuration controls are disabled. Reconnect
to refresh the LIMIT settings. These profiles have been verified
offline against firmware replies.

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
