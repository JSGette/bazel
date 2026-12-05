from pathlib import Path
work = Path(__file__).resolve().parent
stage = work / 'strict-options-alias-staging'
stage.mkdir(exist_ok=False)
for rel in [
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodec.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeAnalysisObjectCodecs.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecIntegrationTest.java',
]:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
rel = 'src/test/java/com/google/devtools/build/lib/skywalker/BUILD'
before = (work / 'build-snapshots/paging113/overlay' / rel).read_text()
anchor = '    srcs = ["NativeBuildOptionsCodecTest.java"],\n    deps = [\n'
assert before.count(anchor) == 1
(stage / rel).write_text(before.replace(anchor, anchor + '        "//src/main/java/com/google/devtools/build/lib/analysis/config:options_diff",\n'), newline='\n')
