# Mobile LAN controller

The optional `dsp408-web` feature serves DSP Raider at `/app/` alongside `/api/v1`.
The API-only `dsp408-http` and managed `dsp408-server` features do not enable the UI.
Open `http://<server-LAN-address>:8181/app/` on a phone in the server's reachable
local network, using the HTTP port configured for that Karaf instance. The server
connects to the DSP; browser clients share its device state and connections.
There is no Node runtime, CDN or build step required on the installed server.
Use the EN/DE selector in the header to switch between English and German. The
browser remembers the language for this server and defaults to English. Switching
languages preserves the selected device, open editors and unsent values.

## Install and connect

For the packaged Linux server, set `webEnabled:true` in
[the persistent server configuration](SERVER-INSTALLATION.md#install-as-an-unprivileged-service-user).
For an existing Karaf installation, build the Controller and pinned protocol
source with [`ci/verify.sh`](../ci/verify.sh), then install the web feature:

```text
feature:repo-add mvn:de.drremote/dsp408-features/0.0.1-SNAPSHOT/xml/features
feature:install dsp408-web
```

`dsp408-all` includes the same browser interface. Install the API, core,
runtime and HTTP bundles from the same build. Add `dsp408-server` for
a fresh managed device registry. Existing Karaf runtime configuration
takes precedence over the feature defaults.

The packaged server starts with an empty registry. Register a processor
through the browser or the [device registry API](HEADLESS-SERVER.md#register-and-operate-devices).
In static Karaf mode, the default is `main` at `192.168.0.166:9761`.
See the [runtime configuration](../dsp408-parent/dsp408-runtime/README.md).
For an existing Karaf instance, configure the HTTP listener
(`org.ops4j.pax.web`, `org.ops4j.pax.web.listening.addresses`) for the intended LAN
interface and choose its HTTP port (`org.osgi.service.http.port`). A loopback-only
listener works on the server itself, not on a phone. The phone needs the server's
LAN address; `localhost` on the phone refers to the phone. This increment assumes
a trusted local network: the API has no account/login system and is not an
Internet-access service. Explicit foreign-Origin browser POSTs are rejected;
that supplements same-origin delivery and does not authenticate LAN clients.

Loading the page only reads cached server data. Select a configured processor
and press **Connect** if needed. The channel cards follow the connected
processor's physical input/output count. Each card shows the controls and
meter data its profile supplies. Loading, device selection and monitoring use
cached data.

In managed mode, **Add USB device** registers a processor on the server host.
Enter the device ID and its Linux path or Windows HID selector. Leave the
selector blank for a single matching device attached to the server.
Then select **Connect** to open the connection. Mini and Mini Pro sessions
show live meters and stored settings in the `READ_ONLY` cache phase.
On supported Linux HID connections, open **Channel links** to review,
apply or resume a checked edit. A successful link edit updates the stored
settings shown in the browser. To reread settings without editing, disconnect
and connect again. See the [channel link guide](CHANNEL-LINK-EDITOR.md).

## Fast normal controls

The browser sends `verify:false` for TCP parameter writes by default. Gain previews
locally while dragging and sends on release or keyboard change.
Delay sends through Apply. No device-wide synchronization is required after a
change. The app admits one write at a time and never builds an offline queue.

**ACK received** confirms that the device acknowledged the request; it is not a
measured readback. The normalized codec value is displayed with its evidence.
Enable **Read back after every change** in verification settings for optional
per-parameter checking. The app disables controls with unsupported readback
mappings in this mode. Checked compact DSP edits always verify readback.
On USB, the browser requires readback for the supported Linux FIR408 V0113P
Out8 gain write. See the [firmware and transport table](../README.md#firmware-profiles).
An initially unknown mute can explicitly be set to muted without inventing an
unmuted initial state. It cannot implicitly unmute an unknown channel.

The browser opts into the interactive API path with `Prefer: wait=0`. Runtime
transactions and the physical command queue use atomic admission: a slow
synchronization/store/other control or pending work returns `503`, structured
`REJECTED`, `dsp_busy`, `transmitted:false` rather than waiting behind it. One
already-started short meter or keepalive exchange may finish before an accepted
interactive command. Its reserved next slot cannot be overtaken by later work.
An accepted command still waits for its own ACK. Existing clients without this
preference retain their existing queued-write behavior.

The browser limits the cached preflight to 1500 ms and the write response to
2000 ms. A timeout after submission means **uncertain**, not failed/unsent. It
blocks further writes until explicit recovery; reconnect if disconnected and
then Refresh. The app does not automatically resend a write. These client
limits are not a guarantee that a remote operation was cancelled.

## Live updates and concurrent editors

The current server publishes cached device membership, control snapshots and
meters over [Server-Sent Events](LIVE-UPDATES.md). One stream is open per visible
page. Hidden pages close it; returning or reconnecting obtains fresh cached data.
The page pauses controls while reconnecting. Polling is only a compatibility
fallback for a server without the new endpoints. Opening more browsers does not
add DSP parameter reads or physical meter pollers.

Control snapshots carry a runtime incarnation and monotonic revision. Browser
preflight checks the draft baseline against a fresh RAM snapshot, then submits
its strong ETag through `If-Match`. The Java runtime compares the condition
inside its existing bounded transaction before sending. A stale condition
returns `412`, `revision_conflict`, `transmitted:false` and current cached state.
The page shows a conflict and does not automatically overwrite or replay it.
Independent legacy calls without `If-Match` retain their existing semantics.

Gain previews locally and sends the final release/keyboard value. Only one
command is pending, with at least 150 ms between new command submissions rather
than a growing control queue. Pending, ACK, definite rejection, conflict and
uncertain completion are displayed separately. Late responses cannot replace a
newer pushed revision; a same-ID replacement gets a new incarnation and clears
old drafts. Pushed READY cache state cannot clear an uncertain write.

## Full snapshots

A possibly transmitted write makes the full settings snapshot `STALE`, even
when one field is verified. Controls remain usable after an ACK. **Refresh** is
an explicit full read of the device settings; ordinary monitoring and control
do not trigger it. Unknown, uncalibrated and stale levels are labelled clearly.

Direct edits made through the device panel or another control program become
visible when the server actually receives them; this does not introduce periodic
full DSP dumps. Use explicit Refresh when a fresh physical configuration snapshot
is required. No new authentication or user roles are included in this increment.

## Response delivery and timing

The browser gives each parameter operation a random 128-bit `Idempotency-Key`.
The HTTP service retains its request fingerprint and result/exception, so
transparent browser transport retries with the same key do not call the DSP
service again. Reusing a key for another body or target conflicts. Active
entries are never evicted; capacity exhaustion rejects before executing work.
The cache holds up to 4096 entries and retains completed results for two minutes.
This protection is held in one servlet process, not durable across
restart or expiry. See the [parameter API](PARAMETER-API.md) for its exact limits.

The page shows command timing. `Server-Timing: backend;dur=...` measures parsing,
cache waiting and DSP service execution for that HTTP attempt. Browser totals
also include network, scheduling, JSON handling and, for control feedback, the
cached safety preflight. The difference is not a pure Wi-Fi measurement. A
cached replay measures the replay request, not the original device operation.

## Tests and development

Java21/Maven tests cover packaged resource policies, same-origin handling,
interactive reservations, busy/uncertain outcomes and duplicate HTTP delivery.
The app itself has no runtime dependencies. Node22+ and a pinned development-only
Playwright package run the model and real-browser checks:

```sh
npm ci --ignore-scripts
npm run test:web
npx playwright-core install chromium
npm run test:browser
```

Use `DSP408_BROWSER_BIN=/absolute/path/to/chrome` to reuse an installed local
browser. `DSP408_BROWSER_EVIDENCE_DIR=/absolute/path/to/evidence` saves desktop
and phone screenshots plus controlled network-profile results. The fresh
[Karaf harness](KARAF-INTEGRATION.md) accepts `--browser-check` to run the actual
packaged page through the real API/runtime to an owned loopback DSP peer.
All automated writes target synthetic peers only.

The old experimental Raider emulator is not the hardware reference. Direct
read-only hardware validation and software/network fixtures are separate.
Simulated HTTP jitter, dropped replies and 30-second response stalls reproduce
possible network symptoms; they do not recreate summer RF conditions or prove
that readbacks caused the original live delay. The current code is tested on
its own merits. A successful browser fixture is not a physical audio-write test.
