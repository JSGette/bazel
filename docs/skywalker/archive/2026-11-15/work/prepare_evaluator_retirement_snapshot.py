"""Isolate evaluator retirement from concurrent timing instrumentation."""
from pathlib import Path
import re
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'evaluator-retirement-staging88'
stage.mkdir(exist_ok=False)
files = [
    'src/main/java/com/google/devtools/build/skyframe/MemoizingEvaluator.java',
    'src/main/java/com/google/devtools/build/skyframe/AbstractInMemoryMemoizingEvaluator.java',
    'src/test/java/com/google/devtools/build/skyframe/ValuePublicationTest.java',
    'src/test/java/com/google/devtools/build/lib/skyframe/SkyWalkerEvaluatorRetirementIntegrationTest.java',
]
for rel in files:
    (stage / rel).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / 'skywalker' / rel, stage / rel)
rel = 'src/main/java/com/google/devtools/build/lib/skyframe/SkyframeExecutor.java'
base = (mirror / rel).read_text()
working = (work / 'skywalker' / rel).read_text()
anchor = '  protected MemoizingEvaluator memoizingEvaluator;\n'
assert base.count(anchor) == 1
base = base.replace(anchor, anchor + '  private boolean evaluatorDiscardPending;\n')
for method in ['Action', 'Package']:
    pattern = rf'(  public void configureSkyWalker{method}ValuePaging\(.*?throws IOException \{{\n)'
    base, count = re.subn(pattern, r'\1    retryPendingEvaluatorDiscard();\n', base, count=1, flags=re.S)
    assert count == 1
start = '  private void discardEvaluator() {'
end = '\n  /**'
assert base.count(start) == working.count(start) == 1
base_start = base.index(start)
working_start = working.index(start)
base = base[:base_start] + working[working_start:working.index(end, working_start)] + base[base.index(end, base_start):]
(stage / rel).parent.mkdir(parents=True, exist_ok=True)
(stage / rel).write_text(base)
files.append(rel)
rel = 'src/test/java/com/google/devtools/build/lib/skyframe/BUILD'
source = (work / 'skywalker' / rel).read_text()
name = 'SkyWalkerEvaluatorRetirementIntegrationTest'
matches = re.findall(rf'java_test\(\n    name = "{name}",\n.*?\n\)\n', source, re.S)
assert len(matches) == 1
base = (mirror / rel).read_text()
assert f'name = "{name}"' not in base
(stage / rel).write_text(base + '\n' + matches[0])
files.append(rel)
(work / 'evaluator-retirement-files88.txt').write_text('\n'.join(files) + '\n')
print('\n'.join(files))
