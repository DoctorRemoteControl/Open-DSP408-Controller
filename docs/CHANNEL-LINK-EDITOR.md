# Channel link groups

On DSP204, DSP206 and DSP408 V0104/V0104P or FIR408 V0113P/V0115P over
LAN or USB HID, and Mini/Mini Pro V010 over USB HID, open **Channel links**
to read both banks or press **Read link groups** to refresh.
`GET /api/v1/links` and `GET /api/v1/dsps/{dspId}/links` return
`channels` in physical order. A single-member group is independent.
A linked row gives its group owner and the complete member list even
when its own `storedMask` is zero. A bank with invalid or contradictory
masks returns `ownerId: null` and an empty `memberIds` for its rows.
The read requires complete replies for the addressed link-word blocks. Block
`0x1C` is 48 bytes on DSP408 V0104/V0104P and 50 bytes on both FIR versions.

The capabilities API reports `channelLinksWritable` for the connected DSP.
Checked edits are available on **DSP204, DSP206 and DSP408 V0104/V0104P**
and **FIR408 V0115P** over LAN, and on **4x4MINI V010** and **4x4MINIPRO V010**
with a verified Linux HID endpoint. The Mini's settings cache stays
`READ_ONLY` while this dedicated operation verifies and publishes updated
stored settings. FIR408 V0113P supports link readback on LAN and USB HID.

Choose **Create group** and select at least two independent channels from the
same bank. The lowest
physical channel becomes the leader. After confirmation, the device copies
its processing settings to the other members, including FIR coefficients on
FIR408. Mini members keep their own names and output routing. To dissolve a
group, select any of its members under **Dissolve group**.
The entire group becomes independent and keeps its current processing settings.
The FIR408 checks the projected total against the original editor's 4096-tap limit.

After a connection loss the browser shows a saved-change notice for the selected
device address, including when reopened with the same browser profile. Reconnect to
the same DSP, open **Channel links** and use **Resume saved link change**.
Mini USB plans bind to the verified HID endpoint. While
the leader and followers still claim the same channel, the affected bank shows
**Unknown**. Reopening the browser or connecting the DSP sends no link writes.
The Controller checks the active preset, stable parts of its configuration and
both banks' raw masks against the saved plan. It starts at the first unfinished
row and verifies the completed banks. The firmware writes rows one at a time.
Recovery was checked for interrupted connections in firmware emulation.
Power loss during a firmware write and physical flash timing remain unverified.
See the [hardware validation log](HARDWARE-VALIDATION.md) for physical test scope.

For API clients, send `{"operation":"create","channels":["out1","out4"]}` to
`POST /api/v1/dsps/{dspId}/links/plan`. For dissolution, use `"dissolve"`
and a single member in `channels`. The response contains the full group
(`memberIds`) and the settings evidence for the edit. The raw mask list has
six rows on DSP204, eight on DSP206 and Mini USB models, and twelve on
either 408. Send the plan response as the body of
`POST /api/v1/dsps/{dspId}/links/apply` with an `Idempotency-Key`
of 16–128 letters, digits or `._~-`. A successful apply returns freshly
read `channels`. Within the two-minute cache window, a repeated delivery of
the same key returns the original outcome. If the connection is interrupted
or the server returns `link_edit_readback_required`, reconnect, read the
groups and explicitly submit the same plan with a new key.
A conflicting preset or mask pattern requires a fresh review before proceeding.

[HTTP OpenAPI specification](../dsp408-parent/dsp408-http/src/main/resources/openapi/dsp408-openapi.json)
