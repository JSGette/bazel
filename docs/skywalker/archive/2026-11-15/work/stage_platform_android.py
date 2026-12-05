"""Isolate reviewed Platform/Android fragments and options v4 from mutable registry WIP."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'platform-android-staging'
stage.mkdir(exist_ok=False)
paths = [
    'src/main/java/com/google/devtools/build/lib/analysis/PlatformConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/rules/android/AndroidConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativePlatformConfigurationCodec.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeAndroidConfigurationCodec.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativePlatformConfigurationCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeAndroidConfigurationCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecTest.java',
]
for rel in paths:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
for rel, kind, names in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_library', ['native_platform_configuration_codec', 'native_android_configuration_codec']),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_test', ['NativePlatformConfigurationCodecTest', 'NativeAndroidConfigurationCodecTest']),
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
