#!/usr/bin/env bash
set -euo pipefail
runtime="$1"
project="$2"
if [[ ! "$runtime" =~ ^/var/tmp/material-files-sync-runtime-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$ ]]; then
    echo 'Unexpected disposable runtime path' >&2
    exit 1
fi
umask 077
mkdir -p -- "$runtime"
python3 - "$runtime/password" <<'PY'
import pathlib, secrets, sys
path = pathlib.Path(sys.argv[1])
if not path.exists():
    path.write_text(secrets.token_urlsafe(32), encoding="utf-8")
    path.chmod(0o600)
PY
export UV_PROJECT_ENVIRONMENT="$runtime/venv"
export UV_CACHE_DIR="$runtime/uv-cache"
uvbin="$(command -v uv || true)"
if [[ -z "$uvbin" ]]; then uvbin="$HOME/.local/bin/uv"; fi
"$uvbin" sync --project "$project" --python python3 --no-dev
"$runtime/venv/bin/python" -c 'import importlib.metadata; print({p:importlib.metadata.version(p) for p in ["paramiko", "wsgidav", "cheroot"]})'
