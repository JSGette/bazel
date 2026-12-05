"""Isolate the native empty-environment correction from concurrent fragment work."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'filegroup-environment-staging'
stage.mkdir(exist_ok=False)
for rel in [
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeConfiguredTargetValueCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeConfiguredTargetValueCodecTest.java',
]:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
for rel, kind, name in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_library', 'native_configured_target_value_codec'),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'java_test', 'NativeConfiguredTargetValueCodecTest'),
]:
    base = (mirror / rel).read_text()
    current = (work / 'skywalker' / rel).read_text()
    pattern = r'^' + kind + r'\(\n    name = "' + re.escape(name) + r'",\n.*?^\)\n'
    matches = re.findall(pattern, current, flags=re.M | re.S)
    assert len(matches) == 1 and len(re.findall(pattern, base, flags=re.M | re.S)) == 1
    isolated, count = re.subn(pattern, lambda _: matches[0], base, flags=re.M | re.S)
    assert count == 1
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(isolated)
