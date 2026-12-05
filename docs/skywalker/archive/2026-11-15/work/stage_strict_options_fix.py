"""Stage only the typed sharding fix over the previously frozen options BUILD targets."""
from pathlib import Path

work = Path(__file__).resolve().parent
stage = work / 'strict-options-fix-staging'
stage.mkdir(exist_ok=False)
for rel in [
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecTest.java',
    'src/main/java/com/google/devtools/build/lib/analysis/test/TestShardingStrategy.java',
]:
    path = stage / rel
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes((work / 'skywalker' / rel).read_bytes())
for rel, source in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'NativeBuildOptionsCodec.java'),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'NativeBuildOptionsCodecTest.java'),
]:
    before = (work / 'build-snapshots/paging106/overlay' / rel).read_text()
    anchor = '    srcs = ["' + source + '"],\n    deps = [\n'
    assert before.count(anchor) == 1
    after = before.replace(anchor, anchor + '        "//src/main/java/com/google/devtools/build/lib/analysis:test/test_sharding_strategy",\n')
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(after, newline='\n')
print(stage)
