from pathlib import Path
work = Path(__file__).resolve().parent
stage = work / 'strict-options-unicode-staging'
stage.mkdir(exist_ok=False)
rel = 'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecTest.java'
target = stage / rel
target.parent.mkdir(parents=True)
target.write_bytes((work / 'skywalker' / rel).read_bytes())
build = 'src/test/java/com/google/devtools/build/lib/skywalker/BUILD'
before = (work / 'build-snapshots/paging108/overlay' / build).read_text()
anchor = '    srcs = ["NativeBuildOptionsCodecTest.java"],\n    deps = [\n'
assert before.count(anchor) == 1
(stage / build).write_text(before.replace(anchor, anchor + '        "//src/main/java/com/google/devtools/build/lib/util:string_encoding",\n'), newline='\n')
