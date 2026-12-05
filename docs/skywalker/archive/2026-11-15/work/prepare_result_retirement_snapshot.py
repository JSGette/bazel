"""Stage result retirement without the concurrently developed native timing hooks."""
from pathlib import Path
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'result-retirement-staging86'
stage.mkdir(exist_ok=False)
files = [
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyWalkerRequest.java',
    'src/test/java/com/google/devtools/build/lib/skyframe/SkyWalkerResultTargetsTest.java',
    'src/test/java/com/google/devtools/build/lib/skyframe/BUILD',
    'src/test/java/com/google/devtools/build/lib/buildtool/SkyWalkerPackagePagingIntegrationTest.java',
]
for rel in files:
    (stage / rel).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / 'skywalker' / rel, stage / rel)
rel = 'src/main/java/com/google/devtools/build/lib/skyframe/SkyframeExecutor.java'
base = (mirror / rel).read_text()
working = (work / 'skywalker' / rel).read_text()
start = '  public void setSkyWalkerRequest(@Nullable SkyWalkerRequest request) {'
end = '  private ImmutableMap<SkyFunctionName, SkyFunction> skyFunctions() {'
assert base.count(start) == working.count(start) == 1
assert base.count(end) == working.count(end) == 1
data = base[:base.index(start)] + working[working.index(start):working.index(end)] + base[base.index(end):]
(stage / rel).parent.mkdir(parents=True, exist_ok=True)
(stage / rel).write_text(data)
files.append(rel)
(work / 'result-retirement-files86.txt').write_text('\n'.join(files) + '\n')
print('\n'.join(files))
