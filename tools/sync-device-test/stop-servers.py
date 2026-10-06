#!/usr/bin/env python3
"""Stop only the disposable server process whose exact fixture root matches."""
import argparse
import os
from pathlib import Path
import signal
import time
import uuid


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_id")
    args = parser.parse_args()
    run_id = str(uuid.UUID(args.run_id))
    runtime = Path("/var/tmp/material-files-sync-runtime-" + run_id)
    root = "/tmp/material-files-sync-device-" + run_id
    if runtime.is_symlink() or not runtime.is_dir():
        raise ValueError("Expected a real disposable runtime directory")
    pid = int((runtime / "servers.pid").read_text().strip())
    command_file = Path(f"/proc/{pid}/cmdline")
    if not command_file.exists():
        print("Owned server process already exited")
        return
    command = command_file.read_bytes().decode().rstrip("\0").split("\0")
    if command[0] != str(runtime / "venv/bin/python") or len(command) < 4 or not command[1].endswith("/sync-device-test/servers.py"):
        raise ValueError("PID no longer belongs to the test server")
    index = command.index("--root")
    if command[index + 1] != root:
        raise ValueError("Server process belongs to a different fixture root")
    os.kill(pid, signal.SIGTERM)
    deadline = time.monotonic() + 15
    while command_file.exists() and time.monotonic() < deadline:
        time.sleep(0.25)
    if command_file.exists():
        raise RuntimeError("Owned server did not exit after SIGTERM")
    print("Owned SFTP and WebDAV servers stopped; fixture data retained")


if __name__ == "__main__":
    main()
