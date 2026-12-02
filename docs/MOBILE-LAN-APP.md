# Mobile LAN controller

Open `http://<server-LAN-address>:8181/app/` to use the shared DSP console. The optional
`dsp408-web` feature serves the English and German interface from the Controller HTTP bundle.
Browser clients use the existing Java API at `/api/v1` and share the persistent server connections.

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

## Choose a processor

**Device connection** lists registered processors. Select one to view its physical channels.
Switching between connected processors keeps their server sessions open. **Disconnect** releases
the selected device. In the managed registry, **Manage devices** registers a TCP address or USB
selector. An empty USB selector uses the automatically selected HID device on the Java server host.
Linux paths and Windows HID selectors refer to that host.

To configure a monitoring server, set `httpReadOnly: true` in its server JSON, or set
`readOnly=true` on Karaf PID `de.drremote.dsp408.web`. This mode lets browsers select connected
devices and view data. The API rejects device mutations, registration, removal and connection changes.
The packaged server uses the persistent registry and device auto-connect settings independently of tabs.

## Use the console

- **Overview → Gain** shows physical channels, device names, meters and indicators. Open a channel's gain
  strip and release the gain slider to apply its value. **Soundcheck meters** opens a larger meter view.
- The left sidebar lists physical channels under **Inputs** and **Outputs**. On a phone, open **Menu**, then choose a channel to
  open its basic settings and links, **PEQ**, **Crossovers** or an available **Gate**, **Compressor**
  or **Limiter**. Each bank remembers its selected channel and editor.
  A saved link plan stays with the registered device, endpoint and firmware. A fresh confirmation
  resumes an interrupted edit. [Channel links](CHANNEL-LINK-EDITOR.md)
- **Overview → Matrix** shows the routing matrix. **Crossovers** shows each output's filters and frequency response.
  Available reads and edits depend on the native firmware, transport and group membership.
- The preset button in the header opens the directory for recalling and storing presets. The **Device settings** gear opens test-tone controls and configuration export.
- The device management page also has **Require readback for every scalar change**. TCP defaults
  to a device ACK. Compact scalars and supported USB writes always require checked readback. The
  console labels acknowledged commands separately from verified readings. A possibly transmitted
  write with an unknown outcome requires an explicit refresh or reconnection.
- The server streams cached control snapshots and meters. Browser writes retain the reviewed
  revision and the native request key. A concurrent edit can produce a revision conflict before
  transmission. [Parameter writes](PARAMETER-API.md) · [Live updates](LIVE-UPDATES.md)

### Direct USB processing

Select a physical input or output, then open **PEQ** or its dynamics processor.
An independent channel on DSP408 V0104 or FIR408 V0113P supports the edits in the
[direct USB processing table](../dsp408-parent/dsp408-http/README.md#direct-usb-processing).
**Apply** sends the reviewed settings. The Controller verifies the stored values after
the acknowledgement. If the channel becomes linked or another editor changes the row,
reload it before applying a new draft.

Select a FIR408 V0113P output and open **Crossovers** to read its signal path.
In IIR mode, edit the high-pass or low-pass cutoff and slope independently.
In IIR mode, **FIR generator** opens the stored FIR settings while IIR stays active.
Choose **Read FIR generator** to see the filter type, window, cutoffs and taps.
Switching the signal path to FIR checks the processor's shared tap budget.
Each edit uses the control revision shown when its form was read. Reopen the
view to review another form after a change advances that revision.

## Update the packaged UI

Edit DSP screens, styles and translations in `web/` of
[`DoctorRemoteControl/dsp408-console-ui`](https://github.com/DoctorRemoteControl/dsp408-console-ui).
Set `UI_CHECKOUT` to that checkout and `UI_REVISION` to the chosen commit.
From the Controller root, export and check the snapshot.

```sh
python3 "$UI_CHECKOUT/tools/export_console.py" dsp408-parent/dsp408-http/src/main/resources/web/console --ref "$UI_REVISION"
python3 "$UI_CHECKOUT/tools/export_console.py" dsp408-parent/dsp408-http/src/main/resources/web/console --ref "$UI_REVISION" --check
```

The exporter owns the files listed in `console-ui.json`. VS Code opens these files and
the manifest read-only. The Maven test for `dsp408-http` checks the names and SHA-256
digests using only the Controller checkout.

Java owns `console/console-adapter.js` and the `model.mjs`, `processing.mjs` and
`links.mjs` modules one directory up. Together they map the shared operations to
the native API. Device management lives in `registry.html` and `registry.mjs`.
The installed HTTP bundle contains all of these resources for offline use.
Run `npm run test:web` for the session and adapter, and `npm run test:browser` for the shared
entry point against controlled HTTP fixtures. Set `DSP408_BROWSER_BIN` to use an installed Chromium.
