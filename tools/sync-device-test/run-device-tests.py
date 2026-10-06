#!/usr/bin/env python3
"""Run selected real Android sync tests without printing disposable credentials."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
import uuid

PACKAGE = "me.zhanghai.android.files"
CLASS = PACKAGE + ".sync.SyncDeviceIntegrationTest"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", required=True)
    parser.add_argument("--adb-server-port", type=int, default=5038)
    parser.add_argument("--serial", default="emulator-5556")
    parser.add_argument("--session", type=Path, required=True)
    parser.add_argument("--methods", required=True, help="comma-separated test method names")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--timeout", type=int, default=600)
    args = parser.parse_args()
    session = json.loads(args.session.read_text(encoding="utf-8-sig"))
    run_id = str(uuid.UUID(session["runId"]))
    expected_runtime = "/var/tmp/material-files-sync-runtime-" + run_id
    if session["runtimeRoot"] != expected_runtime:
        raise ValueError("Unexpected disposable runtime path")
    if not re.fullmatch(r"emulator-\d+", args.serial):
        raise ValueError("Only a disposable emulator may be used")
    adb = [args.adb, "-P", str(args.adb_server_port), "-s", args.serial]
    avd = subprocess.check_output(adb + ["emu", "avd", "name"], timeout=15).decode()
    if "MaterialFilesSyncTest" not in avd.splitlines():
        raise ValueError("Refusing to operate on an unrelated emulator")
    methods = args.methods.split(",")
    if not methods or any(not re.fullmatch(r"test[A-Za-z0-9]+", name) for name in methods):
        raise ValueError("Invalid instrumentation method selector")
    if "testPrepareBackground" in methods:
        # A periodic job may start immediately after opt-in. Hold its
        # BATTERY_NOT_LOW constraint until instrumentation has fully ended.
        for command in (["shell", "dumpsys", "battery", "unplug"],
                        ["shell", "dumpsys", "battery", "set", "level", "1"]):
            subprocess.run(adb + command, check=True, timeout=15,
                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    password = subprocess.check_output(
        ["wsl", "-d", "Ubuntu", "--exec", "cat", expected_runtime + "/password"], timeout=20
    ).decode("ascii").strip()
    if not re.fullmatch(r"[A-Za-z0-9_-]{32,}", password):
        raise ValueError("Unexpected generated test credential format")
    command = adb + ["shell", "am", "instrument", "-w", "-r", "-e", "class",
        ",".join(CLASS + "#" + method for method in methods),
        "-e", "syncRunId", run_id, "-e", "syncHost", "10.0.2.2",
        "-e", "syncSftpPort", str(session["sftpPort"]),
        "-e", "syncDavPort", str(session["davPort"]),
        "-e", "syncPassword", password,
        PACKAGE + ".test/android.test.InstrumentationTestRunner"]
    try:
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            timeout=args.timeout)
        output = result.stdout.replace(password.encode(), b"<test-password>")
    except subprocess.TimeoutExpired as error:
        output = (error.stdout or b"").replace(password.encode(), b"<test-password>")
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_bytes(output)
        subprocess.run(adb + ["shell", "am", "force-stop", PACKAGE], timeout=15,
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        print(json.dumps({"passed": False, "reason": "instrumentation_timeout", "log": str(args.output)}))
        return 1
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(output)
    text = output.decode("utf-8", errors="replace")
    match = re.search(r"OK \((\d+) tests?\)", text)
    passed = result.returncode == 0 and match is not None and int(match[1]) == len(methods)
    print(json.dumps({"passed": passed, "tests": int(match[1]) if match else None,
        "expectedTests": len(methods), "methods": methods, "log": str(args.output)}))
    if not passed:
        lines = text.splitlines()
        indices = [index for index, line in enumerate(lines) if any(token in line for token in
            ("Error in", "Failure in", "AssertionFailedError", "Caused by:", "shortMsg=", "INSTRUMENTATION_FAILED"))]
        selected: set[int] = set()
        for index in indices[:6]:
            selected.update(range(max(0, index - 1), min(len(lines), index + 7)))
        if not selected:
            selected.update(range(max(0, len(lines) - 25), len(lines)))
        for index in sorted(selected):
            print(lines[index])
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
