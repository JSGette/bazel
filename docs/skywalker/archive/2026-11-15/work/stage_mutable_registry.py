"""Isolate the reviewed bounded mutable generation authority from configuration work."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'mutable-registry-staging'
stage.mkdir(exist_ok=False)
paths = [
    'src/main/java/com/google/devtools/build/lib/skywalker/SqliteCompletionStore.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/MutableGenerationRegistry.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/MutableGenerationRegistryTest.java',
]
for rel in paths:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
for rel, kind, name in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_library', 'mutable_generation_registry'),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_test', 'MutableGenerationRegistryTest'),
]:
    base = (mirror / rel).read_text()
    current = (work / 'skywalker' / rel).read_text()
    pattern = r'^' + kind + r'\(\n    name = "' + re.escape(name) + r'",\n.*?^\)\n'
    matches = re.findall(pattern, current, flags=re.M | re.S)
    assert len(matches) == 1 and ('name = "' + name + '"') not in base
    position = base.index('\njava_') + 1
    (stage / rel).write_text(base[:position] + matches[0] + '\n' + base[position:])
    paths.append(rel)
(stage / 'paths.txt').write_text('\n'.join(paths) + '\n')
print('staged ' + str(len(paths)) + ' complete files')
