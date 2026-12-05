from pathlib import Path
import re
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'evaluator-retirement-fix89'
stage.mkdir(exist_ok=False)
rel = 'src/test/java/com/google/devtools/build/skyframe/ValuePublicationTest.java'
(stage / rel).parent.mkdir(parents=True, exist_ok=True)
shutil.copyfile(work / 'skywalker' / rel, stage / rel)
rel = 'src/test/java/com/google/devtools/build/lib/skyframe/BUILD'
pattern = r'java_test\(\n    name = "SkyWalkerEvaluatorRetirementIntegrationTest",\n.*?\n\)\n'
source = (work / 'skywalker' / rel).read_text()
matches = re.findall(pattern, source, re.S)
assert len(matches) == 1
base, count = re.subn(pattern, lambda _: matches[0], (mirror / rel).read_text(), flags=re.S)
assert count == 1
(stage / rel).parent.mkdir(parents=True, exist_ok=True)
(stage / rel).write_text(base)
