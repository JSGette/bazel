"""Preserve compact evidence; this is not a test runner or benchmark."""
import hashlib
import json
from pathlib import Path
import shutil

workspace = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea')
source = workspace / 'work/skywalker'
runtime = Path('/mnt/skywalker-20261113/reference-tests')
destination = workspace / 'work/results/skywalker-store'
destination.mkdir(parents=True, exist_ok=True)
native_outputs = Path('/mnt/skywalker-20261113/candidate-output/execroot/_main/bazel-out/k8-fastbuild/testlogs/src/test/java/com/google/devtools/build/lib/skywalker/NativeSerializationProbeTest/test.outputs')
copies = {
    'primitive-tests-20.txt': runtime / 'test-result.txt',
    'state-sequence-10000.json': runtime / 'order-campaign-03/order-result.json',
    'process-crashes-1000.json': runtime / 'crash-campaign-02/crash-result.json',
    'process-crashes-1000-class-sha256.json': runtime / 'crash-campaign-02/compiled-class-sha256.json',
    'abandoned-crash-campaign-environment-failure.json': runtime / 'crash-campaign-01/environment-failure.json',
    'scoped-native-temp-recovery-manifest.json': runtime / 'crash-campaign-01-tmp-cleanup-manifest.json',
    'standalone-dependencies.json': runtime / 'dependency-manifest.json',
    'native-serialization-observations-snapshot07.tsv': native_outputs / 'native-serialization-observations.tsv',
}
for name, path in copies.items():
    shutil.copyfile(path, destination / name)

classes = runtime / 'classes/com/google/devtools/build/lib/skywalker'
class_hashes = {str(p.relative_to(runtime)): hashlib.sha256(p.read_bytes()).hexdigest()
                for p in sorted(classes.glob('*.class'))}
(destination / 'primitive-tests-20-and-state-sequence-class-sha256.json').write_text(
    json.dumps(class_hashes, indent=2) + '\n')

source_files = [
    *sorted((source / 'src/main/java/com/google/devtools/build/lib/skywalker').glob('*.java')),
    *sorted((source / 'src/test/java/com/google/devtools/build/lib/skywalker').glob('*.java')),
    source / 'src/main/java/com/google/devtools/build/lib/skywalker/BUILD',
    source / 'src/test/java/com/google/devtools/build/lib/skywalker/BUILD',
    source / 'src/main/java/com/google/devtools/build/lib/skyframe/serialization/analysis/BUILD',
    source / 'src/test/java/com/google/devtools/build/lib/skywalker/completion_store_crash_campaign.py',
    source / 'MODULE.bazel',
]
(destination / 'formatted-source-sha256.json').write_text(json.dumps(
    {str(p.relative_to(source)): hashlib.sha256(p.read_bytes()).hexdigest() for p in source_files},
    indent=2) + '\n')

summary = {
    'upstream_commit': '86c127470f4b0ab25a066788d8436e5cde1e9a0d',
    'source_status': 'Formatted stable source ready for parent native build; class manifests identify executed standalone bytecode. Java formatting followed the last standalone compile and has no semantic changes.',
    'primitive_tests': {'result': 'PASS', 'tests': 20, 'includes': ['4 filesystem alias ownership regressions', 'duplicate payload and adjacency corruption rejection', '3 process-crash cutpoints', 'bounded encoded-byte accounting', 'retained closure and GC']},
    'state_campaign': {'result': 'PASS', 'operations': 10000, 'seed': 1511506142, 'stage': 'after duplicate-corruption and filesystem-alias ownership fixes', 'scope': 'sequential actual-store transitions checked against independent expected map; not concurrent scheduler proof'},
    'crash_campaign': {'result': 'PASS', 'trials': 1000, 'seed': 1511506142, 'stage': 'after duplicate-corruption fix, before filesystem-alias ownership fix; publication path unchanged', 'scope': 'Runtime.halt at 3 publication cutpoints with WAL spill; independent SQLite/checksum recovery checks; not power loss, media tear or exactly-once execution'},
    'first_crash_attempt': 'FAILED_ENV after 210 verified trials: process halt bypassed native extraction cleanup and exhausted root /tmp. This run is not counted as the successful 1000. Verified campaign-owned remnants were recovered; fresh campaign02 uses owned tmp and one hash-verified native library.',
    'native_probe': {'result': 'PASS', 'snapshot': 7, 'scope': 'tiny real genrule/filegroup/Starlark-provider diamond, 8 configured target roots and 2 action execution values; live graph is never evicted', 'findings': ['native configured-target decoding succeeds with codec context; Starlark provider decoding requires BZL_LOAD', 'restored configured targets lose transitivePackages', 'PackageValue native serialization unsupported without PackageCodecDependencies; exploratory reflection blocked by RuleCodec', 'owned NestedSet identities and underlying aliases preserved; Depset wrapper reference identity is not the oracle', 'unowned NestedSet serialization rejected; sentinel still reference-unequal after decoding'], 'capture_status': 'current source adds raw native record captures; snapshot07 observations predate those capture files and must not be called a captured performance dataset'},
    'memory_scope': 'explicit encoded pending/read bytes only; not Skyframe graph, total Java heap, JVM/JDBC/native buffers, OS cache or process RSS',
    'integration_scope': 'SQLite store and ByteBudget are primitives, not a native SkyValue eviction/reload implementation; no M1/M2 native memory gate claimed',
    'timings': 'campaign elapsed times describe verification runs, not comparative benchmark advantages',
    'physical_storage': 'SQLite reference only; no segmented-blockstore implementation or comparison yet',
}
(destination / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
manifest = {p.name: {'sha256': hashlib.sha256(p.read_bytes()).hexdigest(), 'bytes': p.stat().st_size}
            for p in sorted(destination.iterdir()) if p.is_file() and p.name != 'evidence-sha256.json'}
(destination / 'evidence-sha256.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps({'destination': str(destination), 'files': list(manifest)}, indent=2))
