"""Stage typed semantics without concurrent timing targets."""
from pathlib import Path
import re
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'semantics-staging87'
stage.mkdir(exist_ok=False)
files = [
    'src/main/java/net/starlark/java/eval/StarlarkSemantics.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeSemanticsGraphCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeSemanticsGraphCodecTest.java',
]
for rel in files:
    (stage / rel).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / 'skywalker' / rel, stage / rel)
for tree, rule, name in [
    ('main', 'java_library', 'native_semantics_graph_codec'),
    ('test', 'java_test', 'NativeSemanticsGraphCodecTest'),
]:
    rel = f'src/{tree}/java/com/google/devtools/build/lib/skywalker/BUILD'
    source = (work / 'skywalker' / rel).read_text()
    matches = re.findall(rf'{rule}\(\n    name = "{name}",\n.*?\n\)\n', source, re.S)
    assert len(matches) == 1
    base = (mirror / rel).read_text()
    assert f'name = "{name}"' not in base
    (stage / rel).write_text(base + '\n' + matches[0])
    files.append(rel)
(work / 'semantics-files87.txt').write_text('\n'.join(files) + '\n')
print('\n'.join(files))
