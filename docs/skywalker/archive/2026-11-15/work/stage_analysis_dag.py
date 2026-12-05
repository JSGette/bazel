"""Isolate reviewed DAG codecs over the current frozen BUILD files."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'analysis-dag-staging'
stage.mkdir(exist_ok=False)
for rel in [
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeAnalysisObjectCodecs.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeAnalysisObjectCodecsTest.java',
    'src/main/java/com/google/devtools/build/lib/collect/nestedset/NestedSet.java',
]:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
for rel, kind, name in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_library', 'native_analysis_object_codecs'),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_test', 'NativeAnalysisObjectCodecsTest'),
]:
    base = (mirror / rel).read_text()
    current = (work / 'skywalker' / rel).read_text()
    matches = re.findall(r'^' + kind + r'\(\n    name = "' + re.escape(name) + r'",\n.*?^\)\n', current, flags=re.M | re.S)
    assert len(matches) == 1 and ('name = "' + name + '"') not in base
    position = base.index('\njava_') + 1
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(base[:position] + matches[0] + '\n' + base[position:])
print(stage)
