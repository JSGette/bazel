"""Isolate reviewed strict-options files from concurrently edited BUILD files."""
from pathlib import Path
import re
import subprocess

work = Path(__file__).resolve().parent
repo = work / 'skywalker'
stage = work / 'strict-options-staging'
stage.mkdir(exist_ok=False)
paths = [
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecIntegrationTest.java',
    'src/main/java/com/google/devtools/build/lib/util/RegexFilter.java',
    'src/main/java/com/google/devtools/build/lib/analysis/config/PerLabelOptions.java',
]
for rel in paths:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((repo / rel).read_bytes())
for rel, kind, names in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_library', ['native_build_options_codec']),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_test', ['NativeBuildOptionsCodecIntegrationTest', 'NativeBuildOptionsCodecTest']),
]:
    base = subprocess.check_output(['git', '-C', str(repo), 'show', 'HEAD:' + rel]).decode()
    current = (repo / rel).read_text()
    blocks = []
    for name in names:
        matches = re.findall(r'^' + kind + r'\(\n    name = "' + re.escape(name) + r'",\n.*?^\)\n', current, flags=re.M | re.S)
        assert len(matches) == 1 and ('name = "' + name + '"') not in base
        blocks.append(matches[0])
    position = base.index('\njava_') + 1
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(base[:position] + '\n'.join(blocks) + '\n' + base[position:], newline='\n')
print(stage)
