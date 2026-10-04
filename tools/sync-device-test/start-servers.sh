#!/usr/bin/env bash
set -euo pipefail
runtime="$1"
root="$2"
project="$3"
sftp_port="$4"
dav_port="$5"
bash "$project/bootstrap-runtime.sh" "$runtime" "$project"
printf '%s\n' "$$" > "$runtime/servers.pid"
exec "$runtime/venv/bin/python" "$project/servers.py" \
    --root "$root" --password-file "$runtime/password" \
    --sftp-port "$sftp_port" --dav-port "$dav_port" \
    --manifest-file "$runtime/ready.json"
