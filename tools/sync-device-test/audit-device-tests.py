#!/usr/bin/env python3
"""Audit actual fixture bytes independently, or drive the separate background phase."""
from __future__ import annotations

import argparse
import hashlib
import io
import json
from pathlib import Path
import sqlite3
import subprocess
import tarfile
import time
from urllib.parse import unquote, urlsplit
import uuid

PACKAGE = "me.zhanghai.android.files"
JOB_ID = str(0x73790004)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", required=True)
    parser.add_argument("--adb-server-port", type=int, default=5038)
    parser.add_argument("--serial", default="emulator-5556")
    parser.add_argument("--session", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--background", action="store_true")
    parser.add_argument("--timeout", type=int, default=120)
    args = parser.parse_args()
    session = json.loads(args.session.read_text(encoding="utf-8-sig"))
    run_id = str(uuid.UUID(session["runId"]))
    runtime = "/var/tmp/material-files-sync-runtime-" + run_id
    server_root = "/tmp/material-files-sync-device-" + run_id
    if session["runtimeRoot"] != runtime or session["serverRoot"] != server_root:
        raise ValueError("Unexpected disposable VM directory")
    adb = [args.adb, "-P", str(args.adb_server_port), "-s", args.serial]

    def call(*command: str, timeout: int = 20) -> bytes:
        return subprocess.check_output(adb + list(command), timeout=timeout, stderr=subprocess.PIPE)

    if "MaterialFilesSyncTest" not in call("emu", "avd", "name").decode().splitlines():
        raise ValueError("Refusing to operate on an unrelated emulator")
    args.output_dir.mkdir(parents=True, exist_ok=True)

    def device_json(name: str) -> dict:
        return json.loads(call("exec-out", "run-as", PACKAGE, "cat", "files/" + name))

    def save(name: str, data: object) -> None:
        (args.output_dir / name).write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    if args.background:
        state = device_json("sync-device-state-" + run_id + ".json")
        if state["runId"] != run_id:
            raise ValueError("Background state belongs to another session")
        task_ids = state["taskIds"]
        task_count = len(task_ids)
        if task_count != 6 or task_count != len(state["fixtures"]) or len(set(task_ids)) != task_count:
            raise ValueError("Expected isolated tasks matching every prepared fixture")
        expected_cases = {(provider, mode) for provider in ("LOCAL", "SFTP", "DAV") for mode in ("ONE_WAY", "TWO_WAY")}
        if {(fixture["provider"], fixture["mode"]) for fixture in state["fixtures"]} != expected_cases:
            raise ValueError("Expected the complete provider and direction matrix")
        before_db = sqlite3.connect(":memory:")
        try:
            before_db.deserialize(call("exec-out", "run-as", PACKAGE, "cat", "no_backup/folder-sync.db"))
            before_records = {row[0]: json.loads(row[1]) for row in before_db.execute("SELECT id,state FROM tasks") if row[0] in task_ids}
        finally:
            before_db.close()
        save("background-before-job.json", before_records)
        if len(before_records) != task_count or any(record["status"] != "IDLE" or record["lastRun"] != 0 or record["initialized"] for record in before_records.values()):
            raise RuntimeError("Background tasks must be fresh and idle after instrumentation ends")
        # This proves the following completion occurs after instrumentation, rather
        # than counting a job that might have run during the prepare phase.
        component = call("shell", "cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-p", PACKAGE).decode().strip().splitlines()[-1]
        if not component.startswith(PACKAGE + "/"):
            raise ValueError("Could not resolve the test app's main activity")
        launch = call("shell", "am", "start", "-W", "-n", component).decode()
        call("shell", "input", "keyevent", "KEYCODE_HOME")
        job = call("shell", "cmd", "jobscheduler", "run", "-f", PACKAGE, JOB_ID).decode()
        if "Running job" not in job:
            raise RuntimeError("JobScheduler rejected the prepared sync job: " + job)
        deadline = time.monotonic() + args.timeout
        records: dict[str, dict] = {}
        logs: list[dict] = []
        while time.monotonic() < deadline:
            # Read a copy of the application's actual SQLite database; never write to the app DB.
            raw = call("exec-out", "run-as", PACKAGE, "cat", "no_backup/folder-sync.db")
            db = sqlite3.connect(":memory:")
            try:
                db.deserialize(raw)
                records = {row[0]: json.loads(row[1]) for row in db.execute("SELECT id,state FROM tasks") if row[0] in task_ids}
                logs = [dict(taskId=row[0], event=row[1], path=row[2]) for row in db.execute("SELECT task_id,event,path FROM logs") if row[0] in task_ids]
            except sqlite3.DatabaseError:
                time.sleep(0.25)
                continue
            finally:
                db.close()
            if len(records) == task_count and all(record["status"] == "COMPLETE" for record in records.values()):
                break
            if any(record["status"] in {"ERROR", "PAUSED", "CONFLICT", "DELETION_REVIEW"} for record in records.values()):
                break
            time.sleep(0.5)
        completed = len(records) == task_count and all(record["status"] == "COMPLETE" for record in records.values())
        logged = all(any(log["taskId"] == task_id and log["event"] == "COMPLETE" for log in logs) for task_id in task_ids)
        save("background-job-audit.json", dict(completed=completed, logged=logged, launch=launch, job=job, records=records, logs=logs))
        print(json.dumps(dict(taskCount=task_count, backgroundCompleted=completed, completionLogged=logged, statuses={key: value["status"] for key, value in records.items()})))
        return 0 if completed and logged else 1

    manifests = device_json("sync-device-manifests-" + run_id + ".json")
    if manifests["runId"] != run_id:
        raise ValueError("Fixture manifests belong to another session")
    save("device-manifests.json", manifests)
    project = Path(__file__).resolve().parent.as_posix()
    # The tools live on the Windows workspace, read-only from inside the WSL VM.
    drive, suffix = project.split(":", 1)
    server_script = "/mnt/" + drive.lower() + suffix + "/servers.py"
    snapshot = json.loads(subprocess.check_output(["wsl", "-d", "Ubuntu", "--exec", runtime + "/venv/bin/python", server_script, "--snapshot", server_root], timeout=30))
    save("server-manifests.json", snapshot)
    latest = {item["test"]: item for item in manifests["fixtures"]}
    errors: list[str] = []
    audited: list[dict] = []
    skipped: list[str] = []
    for label, fixture in sorted(latest.items()):
        if "left" not in fixture or "right" not in fixture or "leftCaptureError" in fixture or "rightCaptureError" in fixture:
            skipped.append(label)
            continue
        for side in ("left", "right"):
            uri = urlsplit(fixture[side + "Uri"])
            root = unquote(uri.path).rstrip("/")
            if uri.scheme == "file":
                prefix = "/storage/emulated/0/Documents/material-files-sync-" + run_id[:30] + "-"
                if not root.startswith(prefix) or not root.endswith("/" + side):
                    raise ValueError("Unexpected local fixture path")
                # Android's run-as SELinux domain cannot read shared storage. The
                # dedicated emulator's adb shell can audit these public folders.
                raw_tar = call("exec-out", "toybox", "tar", "-cf", "-", "-C", root, ".", timeout=30)
                actual: dict[str, str] = {}
                with tarfile.open(fileobj=io.BytesIO(raw_tar), mode="r:") as archive:
                    for item in archive:
                        name = item.name.removeprefix("./").rstrip("/")
                        if not name or name == ".":
                            continue
                        if item.isdir():
                            actual[name] = "D"
                        elif item.isfile():
                            stream = archive.extractfile(item)
                            assert stream is not None
                            digest = hashlib.sha256()
                            size = 0
                            with stream:
                                while block := stream.read(1024 * 1024):
                                    digest.update(block)
                                    size += len(block)
                            actual[name] = f"F:{size}:{digest.hexdigest()}"
                        else:
                            actual[name] = "UNSAFE"
            else:
                share = {"SFTP": "sftp", "DAV": "dav"}.get(fixture["provider"])
                if share is None or not root.startswith("/material-files-sync-" + run_id[:30] + "-"):
                    raise ValueError("Unexpected remote fixture path")
                prefix = root.lstrip("/") + "/"
                actual = {}
                for item in snapshot["trees"][share]:
                    if item["path"].startswith(prefix):
                        name = item["path"][len(prefix):]
                        actual[name] = "D" if item["type"] == "directory" else f"F:{item['size']}:{item['sha256']}" if item["type"] == "file" else "UNSAFE"
            expected = fixture[side]
            if actual != expected:
                differing = sorted(set(actual) | set(expected))
                errors.extend(label + ":" + side + ":" + name for name in differing if actual.get(name) != expected.get(name))
            audited.append(dict(test=label, side=side, entries=len(actual), matched=actual == expected))
    passed = bool(audited) and not errors and not skipped
    save("independent-audit.json", dict(passed=passed, audited=audited, skippedFailedCaptures=skipped, mismatches=errors))
    print(json.dumps(dict(passed=passed, auditedTrees=len(audited), skippedFailedCaptures=skipped, mismatches=errors[:10])))
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
