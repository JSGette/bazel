"""Isolate durable clear-state storage from concurrent configuration codec changes."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'mutable-store-staging'
stage.mkdir(exist_ok=False)
for rel in [
    'src/main/java/com/google/devtools/build/lib/skywalker/SqliteCompletionStore.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/SqliteCompletionStoreTest.java',
]:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
rel = 'src/main/java/com/google/devtools/build/lib/skywalker/BUILD'
base = (mirror / rel).read_text()
current = (work / 'skywalker' / rel).read_text()
pattern = r'^java_library\(\n    name = "completion_store",\n.*?^\)\n'
matches = re.findall(pattern, current, flags=re.M | re.S)
assert len(matches) == 1 and len(re.findall(pattern, base, flags=re.M | re.S)) == 1
isolated, count = re.subn(pattern, lambda _: matches[0], base, flags=re.M | re.S)
assert count == 1
(stage / rel).write_text(isolated)
