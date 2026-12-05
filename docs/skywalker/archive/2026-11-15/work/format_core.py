from pathlib import Path
import subprocess

repo = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker')
java_files = [
    'src/main/java/com/google/devtools/build/lib/analysis/BuildView.java',
    'src/main/java/com/google/devtools/build/lib/buildtool/BuildRequestOptions.java',
    'src/main/java/com/google/devtools/build/lib/buildtool/BuildTool.java',
    'src/main/java/com/google/devtools/build/lib/outputfilter/OutputFilteringModule.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyWalkerDirectoryFunction.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyWalkerRequest.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyframeBuildView.java',
    'src/main/java/com/google/devtools/build/lib/skyframe/SkyframeExecutor.java',
    'src/test/java/com/google/devtools/build/lib/buildtool/SkyWalkerBuildIntegrationTest.java',
    'src/test/java/com/google/devtools/build/lib/buildtool/SkyWalkerDiscoveryOrderIntegrationTest.java',
    'src/test/java/com/google/devtools/build/lib/buildtool/SkyWalkerGraphRetentionIntegrationTest.java',
]
build_files = [
    'src/main/java/com/google/devtools/build/lib/analysis/BUILD',
    'src/main/java/com/google/devtools/build/lib/buildtool/BUILD',
    'src/main/java/com/google/devtools/build/lib/outputfilter/BUILD',
    'src/main/java/com/google/devtools/build/lib/skyframe/BUILD',
    'src/test/java/com/google/devtools/build/lib/buildtool/BUILD',
]
tools = Path('/home/jgett/bazel-multiworktree-20261031/local-tools')
subprocess.run(['/mnt/skywalker-20261113/jdk25/bin/java', '-jar',
                str(tools / 'google-java-format-1.30.0.jar'), '-i',
                *[str(repo / f) for f in java_files]], check=True)
subprocess.run([str(tools / 'buildifier-8.2.1'),
                *[str(repo / f) for f in build_files]], check=True)
print(f'Formatted {len(java_files)} Java files and {len(build_files)} BUILD files')
