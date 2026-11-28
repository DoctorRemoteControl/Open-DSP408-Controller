#!/usr/bin/env python3
"""Prove cloud DS activation and one typed write in a disposable loopback Karaf.

The credentials bundle is an explicit TEST FIXTURE, never production IAM. This
smoke installs no IAM implementation and contacts only its own loopback DSP.
The pinned Karaf archive, fresh state requirement, control wrapper and process
ownership checks are shared with karaf-smoke.py. No Maven build is performed.
"""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("karaf_smoke", HERE / "karaf-smoke.py")
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)
OWNER_TOKEN = "fixture-owner-token"


def redact(value):
    if isinstance(value, dict):
        return {key: "<redacted>" if key.lower() == "token" else redact(item)
                for key, item in value.items()}
    if isinstance(value, list):
        return [redact(item) for item in value]
    if isinstance(value, str):
        return re.sub(r"fixture-machine-[0-9a-f-]{36}", "<redacted-fixture-machine>", value)
    return value


class CloudValidation(smoke.HeadlessValidation):
    def cloud(self, path, method="GET", body=None, status=200, authenticated=True):
        request = urllib.request.Request(
            f"http://127.0.0.1:{self.ports['http']}/api/cloud/v1" + path,
            data=json.dumps(body).encode() if body is not None else None, method=method,
            headers={"Content-Type": "application/json", **(
                {"Authorization": "Bearer " + OWNER_TOKEN} if authenticated else {})})
        try:
            response = urllib.request.urlopen(request, timeout=15)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            payload = response.read(1_048_577)
            if len(payload) > 1_048_576:
                raise AssertionError("Cloud response exceeds 1 MiB")
            data = json.loads(payload) if payload else None
            item = {"path": path, "method": method, "status": response.status, "body": redact(data)}
        self.result["http"].append(item)
        if item["status"] != status:
            raise AssertionError(f"Expected cloud HTTP {status}: {item}")
        return data

    def wait_for(self, description, action, seconds=30):
        deadline = time.monotonic() + seconds
        last = None
        while time.monotonic() < deadline:
            try:
                last = action()
                if last:
                    return last
            except (OSError, ValueError, urllib.error.URLError) as error:
                last = str(error)
            time.sleep(0.2)
        raise AssertionError(f"Timed out waiting for {description}: {last}")

    def fixture(self):
        repository = Path(self.args.maven_repo).resolve()
        version = self.args.controller_version
        dependencies = [repository / "org/osgi/osgi.core/8.0.0/osgi.core-8.0.0.jar",
                        repository / "org/osgi/org.osgi.service.component/1.5.1/org.osgi.service.component-1.5.1.jar"] + [
            repository / f"de/drremote/{name}/{version}/{name}-{version}.jar"
            for name in ("dsp408-api", "dsp408-cloud-api")]
        for dependency in dependencies:
            if not dependency.is_file():
                raise ValueError("Missing installed fixture dependency: " + str(dependency))
        classes = self.state / "fixture-classes"
        classes.mkdir()
        source = HERE / "fixtures/cloud/FixtureCredentials.java"
        subprocess.run(["javac", "--release", "21", "-cp", os.pathsep.join(map(str, dependencies)),
                        "-d", str(classes), str(source)], check=True, capture_output=True, text=True)
        bundle = self.state / "cloud-credentials-test-fixture.jar"
        subprocess.run(["jar", "--create", "--file", str(bundle), "--manifest",
                        str(HERE / "fixtures/cloud/MANIFEST.MF"), "-C", str(classes), "."],
                       check=True, capture_output=True, text=True)
        self.result["credentialFixture"] = {"fixtureOnly": True, "productionIamTested": False,
                                             "sha256": smoke.digest(bundle)}
        return bundle

    def install(self, bundle):
        self.control("exec", "bundle:install -s " + bundle.as_uri())

    def verify_components(self):
        services = self.control("services")["data"]["items"]
        fixture = next((item for item in services if item["properties"].get("fixture.only") == "true"), None)
        if fixture is None:
            raise AssertionError("Fixture service did not report actual component runtime state")
        for name in ("de.drremote.dsp408.cloud.core.CloudHubComponent",
                     "de.drremote.dsp408.cloud.http.CloudServlet",
                     "de.drremote.dsp408.cloud.bridge.CloudBridgeComponent"):
            report = self.control("exec", "shell:echo (scr:info " + name + ")")
            description = json.loads(report["data"])
            state = int(fixture["properties"].get("fixture.ds." + name, -1))
            self.result.setdefault("cloudComponents", {})[name] = {"description": description, "state": state}
            # ComponentConfigurationDTO.ACTIVE=8, Bundle.ACTIVE=32 (OSGi DS/core contracts).
            if state != 8 or description["bundle"]["state"] != 32:
                raise AssertionError("Cloud DS component is not active: " + name)
        for interface in ("de.drremote.dsp408.cloud.api.CloudAccess",
                          "de.drremote.dsp408.cloud.api.BridgeCredentials",
                          "de.drremote.dsp408.cloud.api.CloudHub"):
            matches = [item for item in services if interface in item.get("interfaces", [])]
            if len(matches) != 1:
                raise AssertionError("Expected one OSGi service: " + interface)
            if interface.endswith(("CloudAccess", "BridgeCredentials")):
                if matches[0]["properties"].get("fixture.only") != "true":
                    raise AssertionError("Smoke credentials are not the explicit fixture")
        self.result["cloudServices"] = services

    def run(self, peers):
        descriptor = self.inventory()
        fixture = self.fixture()
        self.control("start")
        self.control("wait-ssh")
        self.pid = int((self.home / "karaf.pid").read_text().strip())
        self.result["pid"] = self.pid
        self.control("exec", "feature:repo-add " + descriptor.as_uri())
        self.control("exec", "feature:install dsp408-server")
        self.wait_api()
        self.require_service()
        original_service = self.result["dspService"]["properties"].get("service.id")
        if peers["healthy"].connections:
            raise AssertionError("Disabled auto-connect initiated DSP traffic")
        self.expect("/devices", 201, "POST", {"id": "main", "host": "127.0.0.1",
                    "port": peers["healthy"].port, "library": "fir408", "autoConnect": False})
        if peers["healthy"].connections:
            raise AssertionError("Registering the loopback fixture initiated DSP traffic")
        connected = self.http("/dsps/main/connection/connect", "POST", timeout=60)
        if connected["status"] != 200:
            raise AssertionError(f"Explicit loopback connection failed: {connected}")
        state = self.wait_for("initial cached settings", lambda: self.ready_state())
        reads_before = sum(item[6:8] == "27" for item in peers["healthy"].requests)
        if reads_before != 32:
            raise AssertionError(f"Expected exactly one initial 32-block dump, got {reads_before}")
        version = self.args.controller_version
        repository = Path(self.args.maven_repo).resolve()
        for name in ("dsp408-cloud-api", "dsp408-cloud-core", "dsp408-cloud-http", "dsp408-cloud-bridge"):
            bundle = repository / f"de/drremote/{name}/{version}/{name}-{version}.jar"
            if not bundle.is_file():
                raise ValueError("Install cloud artifacts first; missing " + str(bundle))
            self.result.setdefault("cloudArtifacts", []).append({"path": str(bundle), "sha256": smoke.digest(bundle)})
            self.install(bundle)
        self.install(fixture)
        self.wait_for("cloud servlet", lambda: self.cloud_available())
        self.cloud("/bridges", status=401, authenticated=False)
        enrollment = self.cloud("/bridges", "POST", {"name": "Loopback Karaf smoke"}, status=201)
        bridge = enrollment["bridge"]
        self.result["enrolledBridge"] = bridge
        config = self.home / "etc/de.drremote.dsp408.cloud.bridge.config"
        config.write_text('enabled=B"true"\n' + "\n".join(
            key + "=" + json.dumps(value) for key, value in {
                "endpoint": f"http://127.0.0.1:{self.ports['http']}/api/cloud/v1",
                "bridgeId": bridge["id"], "installId": bridge["installId"], "token": enrollment["token"]}.items()) + "\n")
        config.chmod(0o600)
        path = "/bridges/" + bridge["id"]
        remote = self.wait_for("outgoing bridge cached publication", lambda: self.remote(path), seconds=40)
        initial_observation = remote["observedAtEpochMs"]
        # Remain idle across the servlet's first 10s async long-poll timeout.
        self.wait_for("continued outgoing publications across async idle poll", lambda: (
            value if (value := self.remote(path)) and value["observedAtEpochMs"] >= initial_observation + 11_000 else None), seconds=20)
        remote = self.remote(path)
        snapshot = remote["state"]
        if snapshot["instanceId"] != state["instanceId"]:
            raise AssertionError("Publication replaced the original DSP runtime session")
        request_id = str(uuid.uuid4())
        command = {"id": request_id, "dspId": "main",
                   "expectedEtag": '"' + snapshot["instanceId"] + "." + str(snapshot["revision"]) + '"',
                   "request": {"channelId": "out8", "parameter": "gain", "value": -8, "verify": False}}
        submitted = self.cloud(path + "/commands", "POST", command, status=202)
        if submitted["id"] != request_id:
            raise AssertionError("Command admission returned the wrong identifier")
        outcome = self.wait_for("typed command outcome", lambda: self.completed(path, request_id), seconds=8)
        result = outcome.get("result") or {}
        if (outcome.get("status") != "COMPLETED" or result.get("status") != "ACKNOWLEDGED"
                or result.get("dspId") != "main" or result.get("channelId") != "out8"
                or result.get("parameter") != "gain" or result.get("normalizedValue") != -8
                or result.get("acknowledged") is not True or result.get("transmitted") is not True):
            raise AssertionError(f"Wrong typed conditional write outcome: {outcome}")
        self.result["outcome"] = outcome
        self.wait_for("published changed cached gain", lambda: self.changed_gain(path), seconds=8)
        self.verify_components()
        self.require_service()
        if self.result["dspService"]["properties"].get("service.id") != original_service:
            raise AssertionError("The original DSP service was replaced")
        controls = [item for item in peers["healthy"].requests if item[6:8] in ("34", "35", "36", "38")]
        reads_after = sum(item[6:8] == "27" for item in peers["healthy"].requests)
        if len(controls) != 1 or controls[0][6:10] != "340b" or reads_after != reads_before:
            raise AssertionError(f"Expected one Out8 gain write and no implicit reads: {controls}, {reads_before}->{reads_after}")
        self.result["wireProof"] = {"syntheticOnly": True, "host": "127.0.0.1", "gainRequests": controls,
                                    "initialBlockReads": reads_before, "additionalBlockReads": reads_after - reads_before,
                                    "connections": peers["healthy"].connections}
        self.result["bundles"] = self.control("bundles")["data"]
        if any("cloud.iam" in str(item) for item in self.result["bundles"]["items"]):
            raise AssertionError("Live IAM implementation must not be installed in this smoke")
        cache_hashes = {smoke.digest(item) for item in (self.home / "data/cache").glob("bundle*/version*/bundle.jar")}
        if any(item["sha256"] not in cache_hashes for item in self.result["cloudArtifacts"]):
            raise AssertionError("Installed cloud bundle bytes differ from the selected artifacts")
        self.result["ok"] = True

    def ready_state(self):
        item = self.http("/dsps/main/control-state")
        state = item.get("body") or {}
        return state if item["status"] == 200 and state.get("connected") and state.get("settingsCache", {}).get("ready") else None

    def cloud_available(self):
        try:
            return self.cloud("/bridges").get("bridges") == []
        except AssertionError:
            return False

    def remote(self, path):
        devices = self.cloud(path + "/devices")["devices"]
        return next((item for item in devices if item.get("online") and item.get("state", {}).get("dspId") == "main"), None)

    def completed(self, path, request_id):
        value = self.cloud(path + "/commands/" + request_id)
        return value if value["status"] != "PENDING" else None

    def changed_gain(self, path):
        remote = self.remote(path)
        if remote:
            return next((channel for channel in remote["state"]["channels"]
                         if channel.get("id") == "out8" and channel.get("gainDb") == -8), None)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--maven-repo", required=True)
    parser.add_argument("--state-dir", required=True, help="New or empty owned runtime/evidence directory")
    parser.add_argument("--karaf-archive", required=True, help="Pinned pristine Karaf archive")
    parser.add_argument("--karaf-version", choices=sorted(smoke.KARAF_SHA256), default="4.4.11")
    parser.add_argument("--controller-version", default="0.0.1-SNAPSHOT")
    parser.add_argument("--timeout", type=int, default=180)
    args = parser.parse_args(argv)
    state = smoke.prepare_state(args.state_dir)
    validation = CloudValidation(args, state)
    started = time.monotonic()
    peer = smoke.FakeDsp(allow_parameter_writes=True)
    try:
        with peer:
            try:
                validation.provision({"healthy": peer})
                (validation.home / "etc/de.drremote.dsp408.cloud.config").write_text(
                    "registry.file=" + json.dumps(str(state / "bridge-registry.json")) + "\n")
                validation.run({"healthy": peer})
            except (Exception, KeyboardInterrupt) as error:
                validation.result["ok"] = False
                validation.result["error"] = f"{type(error).__name__}: {error}"
                if validation.home:
                    for action in ("bundles", "services", "errors"):
                        try:
                            validation.control(action, check=False, timeout=30)
                        except Exception:
                            pass
                    for name in ("de.drremote.dsp408.cloud.core.CloudHubComponent",
                                 "de.drremote.dsp408.cloud.http.CloudServlet",
                                 "de.drremote.dsp408.cloud.bridge.CloudBridgeComponent"):
                        try:
                            validation.control("exec", "shell:echo (scr:info " + name + ")", check=False, timeout=30)
                        except Exception:
                            pass
            finally:
                try:
                    validation.shutdown()
                except Exception as error:
                    validation.result["shutdownError"] = str(error)
                    validation.result["ok"] = False
    finally:
        validation.result["peer"] = peer.evidence()
        if (peer.forbidden or peer.errors or not validation.result["peer"]["workersStopped"]
                or not validation.result["peer"]["acceptThreadStopped"]):
            validation.result["ok"] = False
        validation.result["seconds"] = round(time.monotonic() - started, 3)
        result = json.dumps(redact(validation.result), indent=2) + "\n"
        (state / "result.json").write_text(result)
        print(result)
    return 0 if validation.result["ok"] else 1


if __name__ == "__main__":
    def interrupted(signum, frame):
        raise KeyboardInterrupt(f"Signal {signum}")
    signal.signal(signal.SIGTERM, interrupted)
    sys.exit(main())
