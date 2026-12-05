"""Stage the buffer-ledger slice without concurrent catalog/traversal BUILD edits."""
from pathlib import Path
import shutil

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
stage = work / 'shared-buffer-staging79'
stage.mkdir(exist_ok=False)
files = [
    'src/main/java/com/google/devtools/build/lib/skywalker/ByteBudget.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/SqliteCompletionStore.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/SkyWalkerActionValuePager.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/SkyWalkerPackageValuePager.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyframeExecutor.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/ByteBudgetTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/SkyWalkerActionValuePagerTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/SqliteCompletionStoreTest.java',
]
for rel in files:
    (stage / rel).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / 'skywalker' / rel, stage / rel)
for rel in [
    'src/main/java/com/google/devtools/build/lib/skyframe/BUILD',
    'src/test/java/com/google/devtools/build/lib/skywalker/BUILD',
]:
    data = (mirror / rel).read_text()
    anchor = '        "//src/main/java/com/google/devtools/build/lib/skywalker:action_value_pager",\n'
    if rel.startswith('src/test'):
        start = data.index('    name = "SkyWalkerActionValuePagerTest",')
        end = data.index('\n)\n', start)
    else:
        start, end = 0, len(data)
    block = data[start:end]
    assert block.count(anchor) == 1
    block = block.replace(anchor, anchor + '        "//src/main/java/com/google/devtools/build/lib/skywalker:byte_budget",\n')
    (stage / rel).parent.mkdir(parents=True, exist_ok=True)
    (stage / rel).write_text(data[:start] + block + data[end:])
    files.append(rel)
(work / 'shared-buffer-files79.txt').write_text('\n'.join(files) + '\n')
print('\n'.join(files))
