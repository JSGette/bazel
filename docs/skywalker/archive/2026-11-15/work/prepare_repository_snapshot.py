"""Stage repository observations and the reviewed reservation-error cleanup fix."""
from pathlib import Path
import re
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'repository-staging91'
stage.mkdir(exist_ok=False)
files = [
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeRepositoryGraphCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeRepositoryGraphCodecTest.java',
]
for rel in files:
    (stage / rel).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / 'skywalker' / rel, stage / rel)
for tree, rule, name in [
    ('main', 'java_library', 'native_repository_graph_codec'),
    ('test', 'java_test', 'NativeRepositoryGraphCodecTest'),
]:
    rel = f'src/{tree}/java/com/google/devtools/build/lib/skywalker/BUILD'
    source = (work / 'skywalker' / rel).read_text()
    matches = re.findall(rf'{rule}\(\n    name = "{name}",\n.*?\n\)\n', source, re.S)
    assert len(matches) == 1
    base = (mirror / rel).read_text()
    assert f'name = "{name}"' not in base
    (stage / rel).write_text(base + '\n' + matches[0])
    files.append(rel)
rel = 'src/main/java/com/google/devtools/build/skyframe/experimental/DiskBackedProcessableGraph.java'
base = (mirror / rel).read_text()
working = (work / 'skywalker' / rel).read_text()
start = '  public synchronized IntVersion nextEvaluationVersion('
end = '  private static byte[] evaluationChecksum('
assert base.count(start) == working.count(start) == 1
assert base.count(end) == working.count(end) == 1
data = base[:base.index(start)] + working[working.index(start):working.index(end)] + base[base.index(end):]
(stage / rel).parent.mkdir(parents=True, exist_ok=True)
(stage / rel).write_text(data)
files.append(rel)
(work / 'repository-files91.txt').write_text('\n'.join(files) + '\n')
print('\n'.join(files))
