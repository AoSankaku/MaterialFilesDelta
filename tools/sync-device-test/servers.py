#!/usr/bin/env python3
"""Real, loopback-only SFTP and WebDAV endpoints for Android sync tests.

The server owns only a fresh path named
``/tmp/material-files-sync-device-<UUID>``. It never removes that path or any
test data. Use ``--snapshot`` after a device run to independently hash both
server-side trees.
"""

from __future__ import annotations

import argparse
import ctypes
import errno
import hashlib
import hmac
import json
import logging
import os
import posixpath
import signal
import socket
import stat
import sys
import threading
import time
import uuid
from pathlib import Path, PurePosixPath
from typing import Any

import paramiko
from cheroot import wsgi
from paramiko import SFTPAttributes, SFTPHandle, SFTPServer, SFTPServerInterface
from wsgidav.fs_dav_provider import FilesystemProvider
from wsgidav.wsgidav_app import WsgiDAVApp


HOST = "127.0.0.1"
ROOT_PREFIX = "material-files-sync-device-"
USERNAME = "sync-test"


def validated_root(value: str, *, must_exist: bool) -> Path:
    """Accept only the exact per-run directory below /tmp; never resolve links."""
    raw = Path(value)
    if not raw.is_absolute() or ".." in raw.parts or raw.parent != Path("/tmp"):
        raise ValueError("root must be an absolute direct child of /tmp")
    if not raw.name.startswith(ROOT_PREFIX):
        raise ValueError(f"root name must start with {ROOT_PREFIX!r}")
    suffix = raw.name[len(ROOT_PREFIX) :]
    try:
        parsed = uuid.UUID(suffix)
    except ValueError as exc:
        raise ValueError("root name must end with a UUID") from exc
    if str(parsed) != suffix.lower():
        raise ValueError("root UUID must use canonical hyphenated form")

    tmp_path = Path("/tmp")
    if tmp_path.is_symlink() or not tmp_path.is_dir():
        raise ValueError("/tmp must be a real directory")
    if raw.parent.resolve(strict=True) != tmp_path:
        raise ValueError("root parent does not resolve to /tmp")

    # lstat avoids following a dangling link at the target. For initial startup,
    # existence is rejected before mkdir(exist_ok=False); snapshots require a
    # real directory and reject a symlink target.
    try:
        st = raw.lstat()
    except FileNotFoundError:
        if must_exist:
            raise ValueError("snapshot root does not exist")
    else:
        if not must_exist:
            raise FileExistsError(f"refusing to reuse existing root: {raw}")
        if not stat.S_ISDIR(st.st_mode):
            raise ValueError("snapshot root must be a real directory")
    return raw


def read_password(path_value: str) -> str:
    path = Path(path_value)
    if not path.is_file() or path.is_symlink():
        raise ValueError("password-file must be a regular file")
    repo_root = Path(__file__).resolve().parents[2]
    resolved = path.resolve(strict=True)
    if resolved == repo_root or repo_root in resolved.parents:
        raise ValueError("password-file must be outside the git working tree")
    if stat.S_IMODE(resolved.stat().st_mode) & 0o077:
        raise ValueError("password-file must not be accessible by group or others")
    password = resolved.read_text(encoding="utf-8")
    if password.endswith("\n"):
        password = password[:-1]
    if password.endswith("\r"):
        password = password[:-1]
    if not password or "\x00" in password:
        raise ValueError("password-file must contain a nonempty UTF-8 password")
    return password


def _parts(remote_path: str) -> tuple[str, ...]:
    if "\x00" in remote_path:
        raise PermissionError(errno.EACCES, "NUL in remote path")
    # Treat both slash forms as separators. SFTP paths are POSIX paths, but
    # treating a backslash as a separator prevents a client from bypassing the
    # virtual root if it is later interpreted on a non-POSIX host.
    normalized = posixpath.normpath("/" + remote_path.replace("\\", "/").lstrip("/"))
    if normalized == "/":
        return ()
    parts = PurePosixPath(normalized).parts[1:]
    if any(part in ("", ".", "..") for part in parts):
        raise PermissionError(errno.EACCES, "path escapes virtual root")
    return parts


class RootedSFTP(SFTPServerInterface):
    """A small SFTP filesystem rooted at one of the isolated test directories."""

    def __init__(self, server: SFTPServer, *args: Any, root: Path, **kwargs: Any):
        super().__init__(server, *args, **kwargs)
        self.root = root

    def _path(self, remote_path: str, *, allow_leaf_symlink: bool = False) -> Path:
        parts = _parts(remote_path)
        current = self.root
        for index, part in enumerate(parts):
            current = current / part
            try:
                item_stat = current.lstat()
            except FileNotFoundError:
                continue
            is_leaf = index == len(parts) - 1
            if stat.S_ISLNK(item_stat.st_mode) and not (is_leaf and allow_leaf_symlink):
                raise PermissionError(errno.EACCES, "symbolic links are not followed by this test server")
        # The root and each existing parent were checked without following
        # symlinks. The only permitted symlink use is lstat/remove/rename of the
        # leaf entry; normal I/O never follows one.
        return current

    @staticmethod
    def _status(exc: OSError) -> int:
        return SFTPServer.convert_errno(exc.errno or errno.EIO)

    def canonicalize(self, path: str) -> str:
        try:
            return "/" + "/".join(_parts(path))
        except OSError:
            # Paramiko's canonicalize contract is a path string. Every actual
            # filesystem operation still rejects NUL and unsafe symlink paths.
            return "/"

    def list_folder(self, path: str) -> list[SFTPAttributes] | int:
        try:
            directory = self._path(path)
            result: list[SFTPAttributes] = []
            with os.scandir(directory) as entries:
                for entry in entries:
                    attrs = SFTPAttributes.from_stat(entry.stat(follow_symlinks=False))
                    attrs.filename = entry.name
                    result.append(attrs)
            return result
        except OSError as exc:
            return self._status(exc)

    def stat(self, path: str) -> SFTPAttributes | int:
        try:
            return SFTPAttributes.from_stat(os.stat(self._path(path), follow_symlinks=False))
        except OSError as exc:
            return self._status(exc)

    def lstat(self, path: str) -> SFTPAttributes | int:
        try:
            return SFTPAttributes.from_stat(os.lstat(self._path(path, allow_leaf_symlink=True)))
        except OSError as exc:
            return self._status(exc)

    def open(self, path: str, flags: int, attr: SFTPAttributes) -> SFTPHandle | int:
        try:
            target = self._path(path)
            safe_flags = flags
            if hasattr(os, "O_NOFOLLOW"):
                safe_flags |= os.O_NOFOLLOW
            fd = os.open(target, safe_flags, 0o666)
            handle = SFTPHandle(flags)
            access = flags & os.O_ACCMODE
            if access == os.O_RDONLY:
                handle.readfile = os.fdopen(fd, "rb")
            elif access == os.O_WRONLY:
                handle.writefile = os.fdopen(fd, "wb")
            else:
                handle.readfile = os.fdopen(os.dup(fd), "rb")
                handle.writefile = os.fdopen(os.dup(fd), "r+b")
                os.close(fd)
            return handle
        except OSError as exc:
            return self._status(exc)

    def remove(self, path: str) -> int:
        try:
            self._path(path, allow_leaf_symlink=True).unlink()
            return paramiko.SFTP_OK
        except OSError as exc:
            return self._status(exc)

    def rename(self, oldpath: str, newpath: str) -> int:
        try:
            source = self._path(oldpath, allow_leaf_symlink=True)
            target = self._path(newpath, allow_leaf_symlink=True)
            # The standard SFTP rename request must fail for an existing target.
            # Do not substitute POSIX rename's overwrite behavior.
            renameat2 = getattr(ctypes.CDLL(None, use_errno=True), "renameat2", None)
            if renameat2 is None:
                return paramiko.SFTP_OP_UNSUPPORTED
            renameat2.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint]
            renameat2.restype = ctypes.c_int
            # Linux RENAME_NOREPLACE makes the SFTP no-overwrite contract atomic.
            result = renameat2(-100, os.fsencode(source), -100, os.fsencode(target), 1)
            if result != 0:
                error = ctypes.get_errno()
                if error in (errno.ENOSYS, errno.EINVAL):
                    return paramiko.SFTP_OP_UNSUPPORTED
                return self._status(OSError(error, os.strerror(error)))
            return paramiko.SFTP_OK
        except OSError as exc:
            return self._status(exc)

    def mkdir(self, path: str, attr: SFTPAttributes) -> int:
        try:
            target = self._path(path)
            mode = attr.st_mode & 0o7777 if attr.st_mode is not None else 0o777
            target.mkdir(mode=mode)
            return paramiko.SFTP_OK
        except OSError as exc:
            return self._status(exc)

    def rmdir(self, path: str) -> int:
        try:
            self._path(path).rmdir()
            return paramiko.SFTP_OK
        except OSError as exc:
            return self._status(exc)

    def chattr(self, path: str, attr: SFTPAttributes) -> int:
        try:
            target = self._path(path)
            if attr.st_mode is not None:
                os.chmod(target, attr.st_mode & 0o7777, follow_symlinks=False)
            if attr.st_size is not None:
                with target.open("r+b") as file:
                    file.truncate(attr.st_size)
            if attr.st_atime is not None or attr.st_mtime is not None:
                current = target.stat(follow_symlinks=False)
                os.utime(
                    target,
                    (
                        attr.st_atime if attr.st_atime is not None else current.st_atime,
                        attr.st_mtime if attr.st_mtime is not None else current.st_mtime,
                    ),
                    follow_symlinks=False,
                )
            return paramiko.SFTP_OK
        except OSError as exc:
            return self._status(exc)


class PasswordSSHServer(paramiko.ServerInterface):
    def __init__(self, password: str):
        self.password = password

    def check_auth_password(self, username: str, password: str) -> int:
        if username == USERNAME and hmac.compare_digest(password, self.password):
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def get_allowed_auths(self, username: str) -> str:
        return "password"

    def check_channel_request(self, kind: str, chanid: int) -> int:
        if kind == "session":
            return paramiko.OPEN_SUCCEEDED
        return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED


class SFTPListener:
    def __init__(self, port: int, root: Path, password: str, host_key: paramiko.PKey):
        self.port = port
        self.root = root
        self.password = password
        self.host_key = host_key
        self.stop_event = threading.Event()
        self.connections: set[paramiko.Transport] = set()
        self.connection_threads: set[threading.Thread] = set()
        self.lock = threading.Lock()
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind((HOST, port))
        self.sock.listen(32)
        self.sock.settimeout(0.5)
        self.thread = threading.Thread(target=self._accept, name="sftp-accept", daemon=True)

    def start(self) -> None:
        self.thread.start()

    def _accept(self) -> None:
        while not self.stop_event.is_set():
            try:
                client, _ = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            worker = threading.Thread(target=self._serve, args=(client,), daemon=True)
            with self.lock:
                self.connection_threads.add(worker)
            worker.start()

    def _serve(self, client: socket.socket) -> None:
        transport: paramiko.Transport | None = None
        current = threading.current_thread()
        try:
            transport = paramiko.Transport(client)
            transport.add_server_key(self.host_key)
            transport.set_subsystem_handler("sftp", SFTPServer, RootedSFTP, root=self.root)
            with self.lock:
                self.connections.add(transport)
            transport.start_server(server=PasswordSSHServer(self.password))
            while transport.is_active() and not self.stop_event.wait(0.25):
                pass
        except (OSError, paramiko.SSHException):
            # Client disconnects and malformed probe connections are routine.
            pass
        finally:
            if transport is not None:
                transport.close()
                with self.lock:
                    self.connections.discard(transport)
            else:
                client.close()
            with self.lock:
                self.connection_threads.discard(current)

    def close(self) -> None:
        self.stop_event.set()
        self.sock.close()
        with self.lock:
            transports = list(self.connections)
            threads = list(self.connection_threads)
        for transport in transports:
            transport.close()
        self.thread.join(timeout=3)
        for thread in threads:
            if thread is not threading.current_thread():
                thread.join(timeout=3)


def make_dav_app(root: Path, password: str) -> WsgiDAVApp:
    config = {
        "provider_mapping": {"/": FilesystemProvider(str(root))},
        "http_authenticator": {
            "domain_controller": None,
            "accept_basic": True,
            "accept_digest": False,
            "default_to_digest": False,
        },
        "simple_dc": {"user_mapping": {"*": {USERNAME: {"password": password}}}},
        "property_manager": True,
        "lock_storage": True,
        "verbose": 0,
    }
    return WsgiDAVApp(config)


def wait_for_dav(thread: threading.Thread, port: int) -> None:
    deadline = time.monotonic() + 15
    last_error: BaseException | None = None
    while time.monotonic() < deadline and thread.is_alive():
        try:
            with socket.create_connection((HOST, port), timeout=0.4) as connection:
                connection.sendall(b"OPTIONS / HTTP/1.0\r\nHost: localhost\r\n\r\n")
                connection.settimeout(0.8)
                response = connection.recv(1024)
                if response.startswith(b"HTTP/"):
                    return
        except OSError as exc:
            last_error = exc
        time.sleep(0.1)
    if last_error is not None:
        raise RuntimeError(f"WebDAV server did not become ready: {last_error}")
    raise RuntimeError("WebDAV server stopped before becoming ready")


def snapshot(root: Path) -> dict[str, Any]:
    trees: dict[str, list[dict[str, Any]]] = {}
    for name in ("sftp", "dav"):
        share = root / name
        if not share.is_dir() or share.is_symlink():
            raise ValueError(f"snapshot share is missing or unsafe: {name}")
        entries: list[dict[str, Any]] = []
        for directory, dirnames, filenames in os.walk(share, followlinks=False):
            directory_path = Path(directory)
            safe_dirs: list[str] = []
            for dirname in sorted(dirnames):
                entry = directory_path / dirname
                if entry.is_symlink():
                    entries.append({"path": entry.relative_to(share).as_posix(), "type": "symlink"})
                else:
                    safe_dirs.append(dirname)
                    entries.append({"path": entry.relative_to(share).as_posix(), "type": "directory"})
            dirnames[:] = safe_dirs
            for filename in sorted(filenames):
                entry = directory_path / filename
                relative = entry.relative_to(share).as_posix()
                if entry.is_symlink():
                    entries.append({"path": relative, "type": "symlink"})
                    continue
                if not entry.is_file():
                    entries.append({"path": relative, "type": "special"})
                    continue
                digest = hashlib.sha256()
                size = 0
                with entry.open("rb") as file:
                    while True:
                        block = file.read(1024 * 1024)
                        if not block:
                            break
                        size += len(block)
                        digest.update(block)
                entries.append({"path": relative, "type": "file", "size": size, "sha256": digest.hexdigest()})
        entries.sort(key=lambda item: item["path"])
        trees[name] = entries
    return {"root": str(root), "trees": trees}


def write_ready_file(path_value: str, data: dict[str, Any]) -> None:
    path = Path(path_value)
    if not path.parent.is_dir() or path.exists() or path.is_symlink():
        raise ValueError("manifest-file parent must exist and target must not exist")
    encoded = (json.dumps(data, ensure_ascii=False, sort_keys=True) + "\n").encode("utf-8")
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(encoded)
    except BaseException:
        try:
            path.unlink()
        except OSError:
            pass
        raise


def serve(args: argparse.Namespace) -> int:
    root = validated_root(args.root, must_exist=False)
    password_path = Path(args.password_file)
    password = read_password(args.password_file)
    if password_path.resolve(strict=True).is_relative_to(root):
        raise ValueError("password-file must be outside the test root")
    if not (1 <= args.sftp_port <= 65535 and 1 <= args.dav_port <= 65535):
        raise ValueError("ports must be between 1 and 65535")
    if args.sftp_port == args.dav_port:
        raise ValueError("SFTP and WebDAV ports must differ")

    # mkdir(exist_ok=False) is the only root-creation operation. Existing paths
    # and symlinks are rejected above, and no cleanup path recursively deletes.
    root.mkdir(mode=0o700, exist_ok=False)
    (root / "sftp").mkdir(mode=0o700)
    (root / "dav").mkdir(mode=0o700)
    private = root / ".server-private"
    private.mkdir(mode=0o700)
    key_path = private / "ssh_host_rsa_key"

    sftp: SFTPListener | None = None
    dav: wsgi.Server | None = None
    dav_thread: threading.Thread | None = None
    stop_event = threading.Event()
    try:
        host_key = paramiko.RSAKey.generate(bits=2048)
        host_key.write_private_key_file(str(key_path))
        key_path.chmod(0o600)

        # SFTP binds synchronously, so its accept loop is live before DAV starts.
        sftp = SFTPListener(args.sftp_port, root / "sftp", password, host_key)
        sftp.start()

        dav = wsgi.Server((HOST, args.dav_port), make_dav_app(root / "dav", password))
        dav_thread = threading.Thread(target=dav.start, name="webdav-server", daemon=True)
        dav_thread.start()
        wait_for_dav(dav_thread, args.dav_port)

        ready = {
            "event": "READY",
            "host": HOST,
            "root": str(root),
            "sftp": {"url": f"sftp://{HOST}:{args.sftp_port}/", "username": USERNAME, "password_file": str(password_path)},
            "webdav": {"url": f"http://{HOST}:{args.dav_port}/", "username": USERNAME, "password_file": str(password_path)},
            "snapshot_root": str(root),
        }
        if args.manifest_file:
            write_ready_file(args.manifest_file, ready)
        print(json.dumps(ready, ensure_ascii=False, sort_keys=True), flush=True)

        def request_stop(signum: int, _frame: Any) -> None:
            logging.info("received signal %s; stopping test servers", signum)
            stop_event.set()

        signal.signal(signal.SIGINT, request_stop)
        signal.signal(signal.SIGTERM, request_stop)
        while not stop_event.wait(0.5):
            if dav_thread is not None and not dav_thread.is_alive():
                logging.error("WebDAV server stopped unexpectedly")
                break
            if sftp is not None and not sftp.thread.is_alive():
                logging.error("SFTP accept loop stopped unexpectedly")
                break
    finally:
        stop_event.set()
        if sftp is not None:
            sftp.close()
        if dav is not None:
            try:
                dav.stop()
            except Exception:
                logging.exception("WebDAV shutdown failed")
        if dav_thread is not None and dav_thread is not threading.current_thread():
            dav_thread.join(timeout=5)
        # Host keys are private server state, not fixture data. Remove only the
        # exact generated key and now-empty private directory; retain both shares.
        try:
            key_path.unlink()
            private.rmdir()
        except (OSError, UnboundLocalError):
            pass
    return 0


def parser() -> argparse.ArgumentParser:
    result = argparse.ArgumentParser(description=__doc__)
    result.add_argument("--root", help="new /tmp/material-files-sync-device-<UUID> directory")
    result.add_argument("--sftp-port", type=int, default=2222)
    result.add_argument("--dav-port", type=int, default=8080)
    result.add_argument("--password-file", help="private UTF-8 file outside the repository")
    result.add_argument("--manifest-file", help="optional new file receiving READY JSON (created mode 0600)")
    result.add_argument("--snapshot", metavar="ROOT", help="print server-side SHA-256 manifests for a stopped or live root")
    return result


def main(argv: list[str] | None = None) -> int:
    logging.basicConfig(level=logging.WARNING, format="%(levelname)s: %(message)s")
    args = parser().parse_args(argv)
    try:
        if args.snapshot:
            root = validated_root(args.snapshot, must_exist=True)
            print(json.dumps(snapshot(root), ensure_ascii=False, sort_keys=True))
            return 0
        if not args.root or not args.password_file:
            parser().error("--root and --password-file are required unless --snapshot is used")
        return serve(args)
    except (OSError, ValueError, RuntimeError) as exc:
        print(f"server setup failed: {exc}", file=sys.stderr, flush=True)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
