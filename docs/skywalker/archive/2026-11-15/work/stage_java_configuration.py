"""Isolate Java fragment, finite owner and options v6 from mutable authority work."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'java-configuration-staging'
stage.mkdir(exist_ok=False)
paths = [
    'src/main/java/com/google/devtools/build/lib/analysis/config/FragmentFactory.java',
    'src/main/java/com/google/devtools/build/lib/rules/java/JavaConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeAnalysisObjectCodecs.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodec.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeJavaConfigurationCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeJavaConfigurationCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeJavaOptionsCollectionsCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecTest.java',
]
for rel in paths:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
for rel, kind, names in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_library', ['native_java_configuration_codec']),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_test', ['NativeJavaConfigurationCodecTest', 'NativeJavaOptionsCollectionsCodecTest']),
]:
    base = (mirror / rel).read_text()
    current = (work / 'skywalker' / rel).read_text()
    for name in names:
        pattern = r'^' + kind + r'\(\n    name = "' + re.escape(name) + r'",\n.*?^\)\n'
        matches = re.findall(pattern, current, flags=re.M | re.S)
        assert len(matches) == 1 and ('name = "' + name + '"') not in base
        position = base.index('\njava_') + 1
        base = base[:position] + matches[0] + '\n' + base[position:]
    (stage / rel).write_text(base)
    paths.append(rel)
(stage / 'paths.txt').write_text('\n'.join(paths) + '\n')
print('staged ' + str(len(paths)) + ' complete files')
