"""Stage only the reviewed native timing slice, preserving independent backend work."""
from pathlib import Path
import shutil
import subprocess

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
stage = work / 'native-timing-staging92'
stage.mkdir(exist_ok=False)
files = [
    'src/main/java/com/google/devtools/build/lib/actions/NativeExecutionTrace.java',
    'src/main/java/com/google/devtools/build/lib/actions/BUILD',
    'src/main/java/com/google/devtools/build/lib/bazel/Bazel.java',
    'src/main/java/com/google/devtools/build/lib/bazel/BUILD',
    'src/main/java/com/google/devtools/build/lib/buildtool/BuildRequestOptions.java',
    'src/main/java/com/google/devtools/build/lib/exec/AbstractSpawnStrategy.java',
    'src/main/java/com/google/devtools/build/lib/sandbox/AbstractSandboxSpawnRunner.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/ActionExecutionFunction.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/ActionExecutionState.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyframeActionExecutor.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyframeExecutor.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/SkyWalkerNativeTimingRecorder.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/SkyWalkerNativeTimingModule.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/BUILD',
    'src/main/java/com/google/devtools/build/skyframe/EvaluationProgressReceiver.java',
    'src/main/java/com/google/devtools/build/skyframe/DirtyAndInflightTrackingProgressReceiver.java',
    'src/main/java/com/google/devtools/build/skyframe/ParallelEvaluator.java',
    'src/main/java/com/google/devtools/build/skyframe/SkyFunctionEnvironment.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeTimingTestReader.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/SkyWalkerNativeTimingRecorderTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/SkyWalkerNativeTimingIntegrationTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/BUILD',
    'src/test/java/com/google/devtools/build/skyframe/DependencyRequestObservationTest.java',
    'src/test/java/com/google/devtools/build/lib/skyframe/SequencedSkyframeExecutorTest.java',
    'src/test/java/com/google/devtools/build/lib/skyframe/BUILD',
]
source_files = [work / 'skywalker' / rel for rel in files]
subprocess.run([
    '/mnt/skywalker-20261113/jdk25/bin/java', '-jar',
    '/home/jgett/bazel-multiworktree-20261031/local-tools/google-java-format-1.30.0.jar', '--replace',
    *[str(path) for path in source_files if path.suffix == '.java'],
], check=True)
subprocess.run([
    '/home/jgett/bazel-multiworktree-20261031/local-tools/buildifier-8.2.1',
    *[str(path) for path in source_files if path.name == 'BUILD'],
], check=True)
for rel in files:
    (stage / rel).parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(work / 'skywalker' / rel, stage / rel)
(work / 'native-timing-files92.txt').write_text('\n'.join(files) + '\n')
print('\n'.join(files))
