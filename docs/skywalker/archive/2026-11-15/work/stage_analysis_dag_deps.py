from pathlib import Path
work = Path(__file__).resolve().parent
stage = work / 'analysis-dag-deps-staging'
stage.mkdir(exist_ok=False)
for rel, source, dependencies in [
    ('src/main/java/com/google/devtools/build/lib/skywalker/BUILD', 'NativeAnalysisObjectCodecs.java', [
        '//src/main/java/com/google/devtools/build/lib/cmdline:LabelValidator',
        '//src/main/java/com/google/devtools/build/lib/packages:package_specification']),
    ('src/test/java/com/google/devtools/build/lib/skywalker/BUILD', 'NativeAnalysisObjectCodecsTest.java', [
        '//src/main/java/com/google/devtools/build/lib/packages:package_specification']),
]:
    before = (work / 'build-snapshots/paging112/overlay' / rel).read_text()
    anchor = '    srcs = ["' + source + '"],\n    deps = [\n'
    assert before.count(anchor) == 1
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(before.replace(anchor, anchor + ''.join('        "' + item + '",\n' for item in dependencies)), newline='\n')
