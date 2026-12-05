"""Snapshot our isolated checkout delta; never copy another task's working tree."""
from pathlib import Path
import json
import hashlib
import subprocess
import tarfile

work = Path(__file__).resolve().parent
repo = work / "skywalker"

def git(*args: str) -> bytes:
    return subprocess.check_output(["git", "-C", str(repo), *args])

base = "86c127470f4b0ab25a066788d8436e5cde1e9a0d"
(work / "candidate.patch").write_bytes(git("diff", "--binary", base))
names = git("ls-files", "--others", "--exclude-standard", "-z").decode().split("\0")
with tarfile.open(work / "candidate-new.tar", "w") as archive:
    for name in filter(None, names):
        path = (repo / name).resolve()
        if not path.is_relative_to(repo.resolve()):
            raise RuntimeError(f"untracked path escapes isolated source: {name}")
        if path.is_file():
            archive.add(path, arcname=name, recursive=False)
(work / "candidate-snapshot.json").write_text(json.dumps({
    "base": base,
    "revision": git("rev-parse", "HEAD").decode().strip(),
    "tree": git("rev-parse", "HEAD^{tree}").decode().strip(),
    "clean": not bool(git("status", "--porcelain")),
    "tracked_changes": git("diff", "--name-only", base).decode().splitlines(),
    "new_files": list(filter(None, names)),
    "files": {name: hashlib.sha256((repo / name).read_bytes()).hexdigest()
              for name in sorted(set(git("diff", "--name-only", base).decode().splitlines())
                                 | set(filter(None, names)))
              if (repo / name).is_file()},
}, indent=2) + "\n")
print("Candidate delta captured")
