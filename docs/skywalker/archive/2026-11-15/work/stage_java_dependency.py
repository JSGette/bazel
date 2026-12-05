"""Repair root staging omission of the reviewed FragmentKey direct dependency."""
from pathlib import Path
import re
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
rel = 'src/main/java/com/google/devtools/build/lib/skywalker/BUILD'
base = (Path('/mnt/skywalker-20261113/candidate-source') / rel).read_text()
pattern = r'^java_library\(\n    name = "native_analysis_object_codecs",\n.*?^\)\n'
blocks = re.findall(pattern, base, re.M | re.S)
assert len(blocks) == 1
block = blocks[0]
needle = '        "//src/main/java/com/google/devtools/build/lib/analysis/config:build_options",\n'
dependency = '        "//src/main/java/com/google/devtools/build/lib/analysis/config:fragment_factory",\n'
assert needle in block and dependency not in block
stage = work / 'java-owner-dependency-staging'
stage.mkdir(exist_ok=False)
target = stage / rel
target.parent.mkdir(parents=True)
target.write_text(base.replace(block, block.replace(needle, needle + dependency)))
