"""Freeze reviewed shared options and materialized Shell/Coverage/Test/Proto fragments."""
from pathlib import Path
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
stage = work / 'configuration-closure-staging'
stage.mkdir(exist_ok=False)
paths = [
    'src/main/java/com/google/devtools/build/lib/analysis/config/BuildOptions.java',
    'src/main/java/com/google/devtools/build/lib/analysis/ShellConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/analysis/test/CoverageConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/analysis/test/TestConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/rules/proto/ProtoConfiguration.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodec.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeAnalysisObjectCodecs.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeShellAndCoverageFragmentCodecs.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeTestConfigurationCodec.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/NativeProtoConfigurationCodec.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeBuildOptionsCodecIntegrationTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeShellAndCoverageFragmentCodecsTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeTestConfigurationCodecTest.java',
    'src/test/java/com/google/devtools/build/lib/skywalker/NativeProtoConfigurationCodecTest.java',
    'src/main/java/com/google/devtools/build/lib/skywalker/BUILD',
    'src/test/java/com/google/devtools/build/lib/skywalker/BUILD',
]
for rel in paths:
    target = stage / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes((work / 'skywalker' / rel).read_bytes())
(stage / 'paths.txt').write_text('\n'.join(paths) + '\n')
print('staged ' + str(len(paths)) + ' complete files')
