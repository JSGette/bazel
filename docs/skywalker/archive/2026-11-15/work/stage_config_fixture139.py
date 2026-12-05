"""Stage only the generated boxed-option fixture compiler setting over frozen138."""
from pathlib import Path

work = Path(__file__).resolve().parent
relative = Path('src/test/java/com/google/devtools/build/lib/skywalker/BUILD')
source = work / 'build-snapshots/paging138/overlay' / relative
before = source.read_text()
needle = '    name = "RawOptionValueStateTest",\n    srcs = ["RawOptionValueStateTest.java"],\n'
addition = ('    # Generated option setters deliberately compare boxed occurrences in this identity fixture.\n'
            '    javacopts = ["-Xep:BoxedPrimitiveEquality:OFF"],\n')
assert before.count(needle) == 1
after = before.replace(needle, needle + addition)
assert needle + addition in (work / 'skywalker' / relative).read_text()
destination = work / 'config-fixture139-staging' / relative
destination.parent.mkdir(parents=True, exist_ok=False)
destination.write_text(after, newline='\n')
print(relative.as_posix())
