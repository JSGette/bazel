"""Freeze reviewed scalar fragment sources separately from subsequent options work."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'scalar-fragments-staging'
stage.mkdir(exist_ok=False)
for rel in [
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeConfigurationFragmentsCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeConfigurationFragmentsCodecTest.java',
    'src/main/java/com/google/devtools/build/lib/bazel/rules/BazelRuleClassProvider.java',
    'src/main/java/com/google/devtools/build/lib/rules/android/BazelAndroidConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/rules/config/ConfigFeatureFlagConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/rules/objc/ObjcConfiguration.java',
]:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
for rel, kind, name in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_library', 'native_configuration_fragments_codec'),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_test', 'NativeConfigurationFragmentsCodecTest'),
]:
    base = (mirror / rel).read_text()
    current = (work / 'skywalker' / rel).read_text()
    pattern = r'^' + kind + r'\(\n    name = "' + re.escape(name) + r'",\n.*?^\)\n'
    matches = re.findall(pattern, current, flags=re.M | re.S)
    assert len(matches) == 1 and ('name = "' + name + '"') not in base
    position = base.index('\njava_') + 1
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(base[:position] + matches[0] + '\n' + base[position:])
