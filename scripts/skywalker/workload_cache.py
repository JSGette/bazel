"""Local repository-cache provenance only; never shares application/action results."""
import hashlib
import json
import os
from pathlib import Path
import stat

import benchmark


def identity(path):
    path = Path(path)
    value = path.lstat()
    if not stat.S_ISDIR(value.st_mode) or path.resolve() != path:
        raise ValueError("repository cache must be a canonical non-symlink directory")
    return {"path": str(path), "device": value.st_dev, "inode": value.st_ino,
            "uid": value.st_uid, "gid": value.st_gid, "mode": stat.S_IMODE(value.st_mode)}


def row(path):
    before = path.lstat()
    value = {"mode": stat.S_IMODE(before.st_mode)}
    if stat.S_ISLNK(before.st_mode):
        value.update(kind="symlink", target=os.readlink(path))
    elif stat.S_ISDIR(before.st_mode):
        value.update(kind="directory")
    elif stat.S_ISREG(before.st_mode):
        value.update(kind="file", size=before.st_size, sha256=benchmark.sha(path))
        after = path.lstat()
        if (before.st_ino, before.st_size, before.st_mtime_ns, before.st_ctime_ns) != (
                after.st_ino, after.st_size, after.st_mtime_ns, after.st_ctime_ns):
            raise ValueError("repository cache file changed while being hashed")
    else:
        raise ValueError("unexpected special file in repository cache")
    return value


def capture(path, destination):
    """Hash regular bytes, symlink text and modes; do not follow symlinks or copy payloads."""
    path = Path(path)
    original = identity(path)
    counts = {"file": 0, "directory": 0, "symlink": 0, "regular_file_bytes": 0}
    digest = hashlib.sha256()
    with Path(destination).open("xb") as stream:
        for directory, dirs, files in os.walk(path, followlinks=False):
            dirs.sort()
            files.sort()
            for name in dirs + files:
                item = Path(directory) / name
                value = row(item)
                counts[value["kind"]] += 1
                counts["regular_file_bytes"] += value.get("size", 0)
                data = (json.dumps({"path": item.relative_to(path).as_posix(), **value},
                                   sort_keys=True, separators=(",", ":")) + "\n").encode()
                stream.write(data)
                digest.update(data)
    if identity(path) != original:
        raise ValueError("repository cache directory identity changed during capture")
    return {"identity": original, "inventory": str(destination),
            "inventory_sha256": digest.hexdigest(), "counts": counts,
            "scope": "regular bytes, modes, directory membership, symlink text; no symlink target or hermetic closure claim"}


def verify(record):
    """Require every captured entry unchanged; permit later cache additions, never deletions."""
    root = Path(record["identity"]["path"])
    if identity(root) != record["identity"]:
        raise ValueError("repository cache directory identity changed")
    inventory = Path(record["inventory"])
    if benchmark.sha(inventory) != record["inventory_sha256"]:
        raise ValueError("repository cache inventory digest changed")
    entries = 0
    with inventory.open(encoding="utf-8") as stream:
        for line in stream:
            expected = json.loads(line)
            relative = Path(expected.pop("path"))
            if relative.is_absolute() or ".." in relative.parts or str(relative) == ".":
                raise ValueError("repository inventory path escapes its root")
            path = root / relative
            if path.parent.resolve().is_relative_to(root) is False:
                raise ValueError("repository inventory parent escapes its root")
            if row(path) != expected:
                raise ValueError("captured repository cache entry changed: " + str(relative))
            entries += 1
    return {"verified_baseline_entries": entries, "inventory_sha256": record["inventory_sha256"],
            "additions_allowed": True, "timestamps_ignored": True}


def validate_registration(manifest, command, root):
    shared = manifest.get("shared_repository_caches")
    if shared is None:
        return {}
    if set(shared) != {"repository_cache", "repo_contents_cache"}:
        raise ValueError("only the two repository caches may be shared")
    created = {str(Path(path).resolve()) for path in command["create_new_directories"]}
    if created != {str(root / "tmp"), str(root / "disk-cache")}:
        raise ValueError("shared-cache run must create fresh application disk cache and temp only")
    for flag, expected in (("disk_cache", root / "disk-cache"),
                           ("output_user_root", root / "user")):
        values = [arg for arg in command["argv"] if arg.startswith("--" + flag + "=")]
        if values != ["--" + flag + "=" + str(expected)]:
            raise ValueError("application cache or server namespace is not fresh")
    result = {}
    for flag, record in shared.items():
        path = Path(record["identity"]["path"])
        if path.is_relative_to(root) or root.is_relative_to(path):
            raise ValueError("shared repository and application namespaces overlap")
        values = [arg for arg in command["argv"] if arg.startswith("--" + flag + "=")]
        if values != ["--" + flag + "=" + str(path)]:
            raise ValueError("repository cache command differs from registration")
        result[flag] = verify(record)
    return result
