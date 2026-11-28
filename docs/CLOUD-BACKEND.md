# Hosted headless backend and outgoing bridge

This opt-in first backend connects account-owned local DSP installations to a
hosted Java21/OSGi service. Both ends run without a UI. Existing LAN installations
are independent of these modules. Nothing is publicly hosted by building them.

## Reused components and boundaries

| Component | Reuse |
| --- | --- |
| Existing DSP API/runtime | Physical connections, cached snapshots, firmware gates, atomic conditional writes and explicit readback |
| DrRemote IAM `IamIdentityApi` | Verified account UUID; no new login/JWT implementation |
| DrRemote IAM `DeviceCredentialService` | Issuing, validating and revoking bridge credentials |
| Token platform | Used through IAM; token values are not stored in the cloud bridge registry |
| Servlet Whiteboard / JDK HTTP client | Async server long polling and outgoing HTTPS connections |

The adapter requires the DrRemote IAM contracts, device API and token API
artifacts at version 1.0.0. Access to an authorized DrRemote Maven repository
or a local installation of those artifacts is required to build the cloud
profile. The default LAN build runs without IAM.

Cloud modules: `dsp408-cloud-api` contains records and service interfaces;
`-core` owns persistent bridge registration, session fencing and bounded commands;
`-http` exposes the API; `-iam` adapts shared authentication; `-bridge` runs at the
DSP site. `-features` is a separate opt-in Karaf descriptor. None is added to the
default LAN archive or enabled by the ordinary server feature.

## Build and install

From the Controller checkout with the pinned sibling protocol checkout present:

```sh
bash ci/verify.sh --cloud
```

This runs the normal Java suite, optional cloud suites and the offline LAN build.
It does not deploy, start services or contact a physical DSP. Cloud tests use
loopback HTTP servers and synthetic DSP services. The ordinary `ci/verify.sh`
continues to build the LAN product without IAM dependencies.

For a cloud host with a configured IAM 1.0.0 backend, add the feature repository:

```text
feature:repo-add mvn:de.drremote/dsp408-cloud-features/0.0.1-SNAPSHOT/xml/features
feature:install dsp408-cloud-server
```

Choose either the shared IAM PostgreSQL or SQLite backend and configure it using
the IAM installation guide. Do not install competing persistence backends. The
cloud HTTP component requires both account and device-credential services; it has
no anonymous fallback. The cloud host does not require a local DspService.

Set PID `de.drremote.dsp408.cloud`, for example in
`etc/de.drremote.dsp408.cloud.cfg` on Karaf:

```properties
registry.file=/var/lib/dsp408-cloud/bridges.json
```

Use an absolute writable path outside the release. One owning JVM holds an
exclusive lock. Ownership/credential IDs are saved with a schema version and
atomic replacement. Corrupt/oversized files fail activation without replacement.
Back up this registry with the corresponding IAM database. Sessions, cached
telemetry and command outcomes are transient; after restart every bridge must
open a new session and publish current state. This is a single-process backend,
not a clustered database deployment.

## Provision a bridge through the API

Obtain an IAM access token using your existing account/login service. Send it as
an Authorization bearer token; no caller-supplied owner ID is accepted.

```sh
curl --fail-with-body https://YOUR-HOST/api/cloud/v1/bridges \
  -H "Authorization: Bearer $IAM_ACCESS_TOKEN" \
  -H 'Content-Type: application/json' -d '{"name":"Main stage"}'
```

The 201 response contains `bridge` (`id`, `ownerId`, `installId`, `name`,
`credentialId`) and `token`. The token is shown only in that response. Install it
as a machine credential at the local bridge; do not use the account token there.
If that response is lost, list and revoke the created bridge, then provision
again; enrollment does not have an automatic retry protocol yet.

On the DSP site, install `dsp408-cloud-bridge` and configure PID
`de.drremote.dsp408.cloud.bridge`:

```properties
enabled=true
endpoint=https://YOUR-HOST/api/cloud/v1
bridgeId=UUID-FROM-ENROLLMENT
installId=UUID-FROM-ENROLLMENT
token=MACHINE-TOKEN-FROM-ENROLLMENT
```

Configuration is required and `enabled` defaults to false. The token metatype is
PASSWORD; protect ConfigAdmin files as secrets. HTTPS uses normal certificate
verification, sends no credentials in URLs, bypasses inherited HTTP proxies and
does not follow redirects. Plain HTTP is permitted only for literal loopback
development endpoints. The site initiates all cloud connections; no incoming
DSP/router port is required by this transport.

Register/connect devices using the existing local API. The bridge never connects,
refreshes or scans hardware implicitly, and publishes at most 32 registered DSPs.
Cached controls are sent when changed; current meters/membership are coalesced
about every 250 ms. These reads do not add physical parameter readbacks or meter
pollers. Polling commands and publishing telemetry use independent workers.

## Account API

All routes below `/api/cloud/v1` require verified account bearer authentication.
Another account receives404 for a bridge or command it does not own.

| Method/path | Result |
| --- | --- |
| POST `/bridges` | 201 enrollment with one-time credential response |
| GET `/bridges` | 200 `{bridges:[...]}` without raw tokens |
| DELETE `/bridges/{bridge}` | 204; revoke credential and remove ownership/session |
| GET `/bridges/{bridge}/devices` | 200 `{devices:[...]}` cached state/meters, observation time and bridge freshness |
| POST `/bridges/{bridge}/commands` | 202 current Outcome;503 offline/busy/capacity,412 stale ETag,409 changed request key |
| GET `/bridges/{bridge}/commands/{id}` | 200 Outcome,404 unknown/expired command |

For a TCP device, command submission has this shape. Use a fresh UUID for
`id` and an explicit JSON boolean for `verify`:

```json
{
  "id":"00000000-0000-0000-0000-000000000001",
  "dspId":"main",
  "expectedEtag":"\"RUNTIME-INSTANCE.3\"",
  "request":{"channelId":"out8","parameter":"gain","value":-8,"verify":false}
}
```

Build the exact ETag from the device's `state.instanceId` and `state.revision`.
Use canonical channel IDs (`ina`–`ind`, `out1`–`out8`) and parameter names (`gain`,
`mute`, `phase`, `delay`). Aliases and alternate casing are rejected before handoff.
The DSP runtime checks it again immediately before its conditional dispatch.
For TCP devices, `verify:false` requests ACK-only control. `verify:true` requires
fresh device readback and can outlast the cloud deadline. USB writes require
`verify:true` and follow the Controller's [firmware and transport limits](PARAMETER-API.md#write-and-verify).

Outcome.status is PENDING, COMPLETED, REJECTED or UNCERTAIN. COMPLETED means a
typed result was received; inspect result.status (ACKNOWLEDGED, VERIFIED,
REJECTED or UNCERTAIN) for physical meaning. Definite unsent bridge errors use
`errorCode` expired/revision_conflict/unavailable; ambiguous delivery uses uncertain.
Revision conflicts can include the current control snapshot.

Only an already waiting bridge with a publication no older than 3 s can receive a
new command. There is one in-flight command per bridge, no offline command queue,
and no automatic resend. Same ID/content replays the retained outcome; changed
content under that ID returns409. Up to 512 outcomes are retained for 120 s; capacity
rejects new commands rather than evicting unexpired keys. Their combined serialized
outcome budget is 16 MiB. Unknown outcomes after
server restart/expiry do not permit blind retries.

The 2 s deadline is checked at connector admission. It cannot cancel an already
entered DSP write. A missing reply becomes UNCERTAIN and holds command admission
until a late reply or a new session. Locally uncertain writes/lost replies hold the
affected DSP across cloud reconnects until an explicit completed full-cache refresh
or new actual runtime identity. Unresolved holds are bounded at 32; they are not evicted
to allow more writes. These protections are process-local, not durable exactly-once
execution across site process crashes.

## Machine transport

These routes require the bound machine credential on every request. IAM validates
realm `dsp408-cloud`, scope `dsp408.bridge`, bridge ID, install ID, owner/site ID,
registered credential ID, status and expiry. Credentials do not grant account API
access. Session IDs are random connection incarnations, not authentication tokens.

| Method/path under `/bridges/{bridge}` | Contract |
| --- | --- |
| POST `/session` | `{installId:UUID}` ->200 Session(id,serverTimeEpochMs) |
| POST `/publish` | Publication(sessionId,sequence,deviceIds,states,meters) ->204 |
| GET `/next?sessionId=UUID` | 200 Command or204 after 10 s, one asynchronous poll |
| POST `/reply` | Reply(sessionId,commandId,dspId,result,errorCode,current) ->204 |

Every new session fences old polls/publications/replies and clears cached device
membership. Publications have strictly increasing sequences and complete state
for newly added devices. Maximum 128 bridges, 32 DSPs each. Bodies are bounded at 1 MiB;
ambiguous/unknown JSON fields, scalar coercions and trailing JSON are rejected.
Accumulated device state per bridge and individual command outcomes have a 960 KiB
serialized budget, reserving headroom below the 1 MiB response limit. Oversized
deltas are rejected atomically with413, retaining the previous valid publication.
HTTP 401 stops the connector until configuration replacement/recreation; it does
not repeatedly retry revoked credentials. HTTP 409 on a machine route opens a new
session, never replays the previous command. A long-lived TLS reverse proxy must
allow the 10 s poll to complete and preserve Authorization headers.

## Remaining product work

Short-lived pairing codes, self-service/mobile UI, shared-user resource grants,
cloud event streaming, quotas/rate limits for a public service, operational cloud
packaging and a live shared-IAM deployment test follow this backend slice.
No public service or changes to the real DSP are implied by the tests/build.
