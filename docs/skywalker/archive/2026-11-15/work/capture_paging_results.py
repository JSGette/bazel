"""Capture immutable test evidence from the dedicated Linux build output."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import shutil
import xml.etree.ElementTree as ET

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('label')
parser.add_argument('--regression', action='store_true')
parser.add_argument('--diagnostic', action='store_true',
                    help='Capture explicitly selected expected-gap observer tests, not validation targets')
parser.add_argument('--native-campaign', action='store_true',
                    help='Capture the separately scheduled native request-order campaign')
parser.add_argument('--only', action='append', default=[])
parser.add_argument('--output-base', type=Path)
parser.add_argument('--runs-per-test', type=int,
                    help='Capture only exactly this many run_N_of_M directories, excluding prior ordinary XML')
options = parser.parse_args()
if sum((options.diagnostic, options.regression, options.native_campaign)) > 1:
    raise ValueError('diagnostic, regression and campaign cohorts are separate')
if options.runs_per_test is not None and options.runs_per_test < 2:
    raise ValueError('repeated-run capture requires at least two runs')
label = options.label
if not label.replace('-', '').isalnum():
    raise ValueError('invalid evidence label')
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
runtime = Path('/mnt/skywalker-20261113')


def validation_state(value):
    path = Path(value)
    if not re.fullmatch(r'/home/jgett/skywalker-validation-[A-Za-z0-9_-]+', value):
        raise ValueError('invalid validation state directory')
    if not path.is_dir() or path.resolve(strict=True) != path:
        raise ValueError('missing or noncanonical validation state directory')
    return path


state = os.environ.get('SKYWALKER_VALIDATION_STATE')
state_output = validation_state(state) / 'output-base' if state else None
output_base = options.output_base or state_output or runtime / 'candidate-output'
if options.output_base is not None or state_output is not None:
    if state_output is not None and output_base != state_output:
        raise ValueError('output base conflicts with SKYWALKER_VALIDATION_STATE')
    if output_base != runtime / 'candidate-output':
        validation_state(str(output_base.parent))
        if output_base.name != 'output-base':
            raise ValueError('validation output base must be named output-base')
    if not output_base.is_dir() or output_base.resolve(strict=True) != output_base:
        raise ValueError('missing or noncanonical explicit output base')
dest = work / 'results/skywalker-paging' / label
targets = [
    'skyframe/InvocationDependencyTest',
    'skyframe/InvocationExternalDependencyTest',
    'skyframe/DiskBackedProcessableGraphTest',
    'skyframe/ExternalValueRestorationRegistryTest',
    'skyframe/MutableValueReadBridgeTest',
    'skyframe/DiskGraphAdjacencyTest',
    'skyframe/OwnedGraphEvaluatorTest',
    'skyframe/RetainedGraphInventoryTest',
    'skyframe/WalkableGraphValueLeaseTest',
    'lib/skyframe/TreeArtifactValueReferenceTest',
    'lib/skyframe/ConfiguredTargetValueReferenceTest',
    'lib/skyframe/BuildDriverValueTest',
    'lib/skyframe/SkyWalkerActionPayloadDiagnosticsTest',
    'lib/skyframe/SkyWalkerRunfilesShapeSurveyTest',
    'lib/skyframe/SkyWalkerConfiguredTargetCensusTest',
    'lib/buildtool/SkyWalkerConfiguredTargetCensusIntegrationTest',
    'lib/skyframe/IncrementalArtifactConflictFinderTest',
    'lib/skyframe/ActionLookupValuesTraversalTest',
    'lib/analysis/TargetConfiguredEventTest',
    'lib/runtime/TargetSummaryPublisherRetentionTest',
    'lib/skywalker/SkyWalkerActionValuePagerTest',
    'lib/skywalker/SkyWalkerRunfilesValuePagerTest',
    'lib/skywalker/RunfilesAdmissionProfileTest',
    'lib/skywalker/BoundedOpaqueGraphCodecTest',
    'lib/skywalker/CommandDiskGraphSessionTest',
    'lib/skywalker/CommandDiskActionPagingSessionTest',
    'lib/skywalker/NativeRunfilesValueCodecTest',
    'lib/skywalker/NativeRunfilesIdentityAdapterTest',
    'lib/skywalker/NativeRunfilesMetadataIdentityTest',
    'lib/skywalker/NativeRunfilesMappingIdentityTest',
    'lib/skywalker/NativeGraphMetadataCodecTest',
    'lib/skywalker/NativeActionEnvironmentCodecTest',
    'lib/skywalker/NativeAnalysisObjectCodecsTest',
    'lib/skywalker/NativeConfiguredTargetValueCodecTest',
    'lib/skywalker/NativeConfigurationFragmentsCodecTest',
    'lib/skywalker/NativeShellAndCoverageFragmentCodecsTest',
    'lib/skywalker/NativeTestConfigurationCodecTest',
    'lib/skywalker/NativeProtoConfigurationCodecTest',
    'lib/skywalker/NativePlatformConfigurationCodecTest',
    'lib/skywalker/NativeAndroidConfigurationCodecTest',
    'lib/skywalker/NativeCppConfigurationCodecTest',
    'lib/skywalker/NativeAppleConfigurationCodecTest',
    'lib/skywalker/NativeDottedVersionCodecTest',
    'lib/skywalker/NativeConfigurationAuxiliaryCodecsTest',
    'lib/skywalker/NativeJavaConfigurationCodecTest',
    'lib/skywalker/NativeJavaOptionsCollectionsCodecTest',
    'lib/skywalker/MutableGenerationRegistryTest',
    'lib/skywalker/NativeConfiguredTargetMutationIntegrationTest',
    'lib/skywalker/NativeConfiguredTargetPublisherTest',
    'lib/skywalker/NativeBuildOptionsCodecTest',
    'lib/skywalker/RawOptionValueStateTest',
    'lib/skywalker/NativeBuildOptionDetailsCodecTest',
    'lib/skywalker/NativeStarlarkConfigurationCodecsTest',
    'lib/skywalker/NativeBuildConfigurationValueCodecTest',
    'lib/skywalker/NativeConfigurationGraphCodecTest',
    'lib/skywalker/NativeBuildOptionsCodecIntegrationTest',
    'lib/skywalker/NativeActionGraphIntegrationTest',
    'lib/skywalker/NativeActionPublicationIntegrationTest',
    'lib/skywalker/NativeArtifactGraphCodecTest',
    'lib/skywalker/NativeTraversalGraphCodecTest',
    'lib/skywalker/NativeSemanticsGraphCodecTest',
    'lib/skywalker/NativeRepositoryGraphCodecTest',
    'lib/skywalker/SkyWalkerNativeTimingRecorderTest',
    'lib/skywalker/SkyWalkerNativeTimingIntegrationTest',
    'lib/skywalker/SkyWalkerPackageValuePagerTest',
    'lib/skywalker/NativeConfiguredTargetSerializationProbeTest',
    'lib/skywalker/NativeStarlarkInfoCodecTest',
    'lib/skyframe/serialization/SerializationLimitsTest',
    'lib/skyframe/ActionExecutionStateTest',
    'lib/skyframe/ActionExecutionRecoveryIntegrationTest',
    'lib/skyframe/SkyWalkerRequestEventTest',
    'lib/skyframe/SkyWalkerRequestStoreTest',
    'lib/skyframe/SkyWalkerDiscoveryCatalogTest',
    'lib/skyframe/SkyWalkerResultTargetsTest',
    'lib/skyframe/SkyWalkerEvaluatorRetirementIntegrationTest',
    'skyframe/SkyValueReferenceTest',
    'lib/buildtool/SkyWalkerActionPagingIntegrationTest',
    'lib/buildtool/SkyWalkerRunfilesPagingIntegrationTest',
    'lib/buildtool/SkyWalkerRunfilesProfileIntegrationTest',
    'lib/buildtool/SkyWalkerCommandDiskGraphIntegrationTest',
    'lib/buildtool/SkyWalkerCommandDiskActionPagingIntegrationTest',
    'lib/buildtool/NativePackageSerializationProbeTest',
    'lib/packages/NativePackageSerializerMalformedBodyTest',
    'lib/buildtool/SkyWalkerPackagePagingIntegrationTest',
    'lib/buildtool/SkyWalkerConfiguredTargetPagingIntegrationTest',
    'lib/buildtool/SkyWalkerNativeFilegroupPublishingIntegrationTest',
    'lib/buildtool/SkyWalkerTestIntegrationTest',
    'lib/buildtool/SkyWalkerRequestRetirementIntegrationTest',
    'lib/buildtool/SkyWalkerRequestCatalogIntegrationTest',
]
if options.regression:
    targets = [
        'lib/actions/ActionsTests',
        'lib/rules/filegroup/FilegroupTests',
        'lib/analysis/RuleConfiguredTargetTest',
        'lib/analysis/RunfilesTest',
        'lib/skyframe/FileArtifactValueTest',
        'lib/analysis/OutputGroupProviderTest',
        'lib/runtime/RuntimeTests',
        'lib/buildtool/TargetSummaryEventTest',
        'lib/collect/nestedset/NestedSetTest',
        'lib/analysis/config/BuildOptionsTest',
        'lib/analysis/config/BuildConfigurationValueTest',
        'lib/analysis/config/FeatureSetTest',
        'lib/analysis/config/PerLabelOptionsTest',
        'lib/util/UtilTests',
        'lib/buildtool/BuildResultListenerIntegrationTest',
        'lib/buildtool/SkyWalkerBuildIntegrationTest',
        'lib/buildtool/SkyWalkerDiscoveryOrderIntegrationTest',
        'lib/buildtool/SkyWalkerGraphRetentionIntegrationTest',
        'lib/buildtool/SkymeldBuildIntegrationTest',
        'lib/outputfilter/OutputFilterTests',
        'lib/skywalker/ByteBudgetTest',
        'lib/skywalker/NativeSerializationProbeTest',
        'lib/skywalker/NativeConfiguredTargetSerializationProbeTest',
        'lib/skywalker/SkyWalkerActionValuePagerTest',
        'lib/skywalker/SqliteCompletionStoreTest',
        'lib/skywalker/SkyWalkerPackageValuePagerTest',
        'skyframe/SkyframeTests',
        'lib/skyframe/serialization/SerializationTests',
        'lib/skyframe/SkyframeErrorProcessorTest',
        'lib/skyframe/ArtifactFunctionTest',
        'lib/skyframe/rewinding/RewindingTest',
        'lib/skyframe/RecursiveFilesystemTraversalFunctionTest',
        'lib/skyframe/SequencedSkyframeExecutorTest',
        'lib/packages/semantics/ConsistencyTest',
        'lib/packages/PackagesTests',
        'lib/packages/StarlarkProviderCodecTest',
        'lib/analysis/AnalysisCachingTest',
        'lib/analysis/ConfiguredTargetTransitivePackagesTest',
    ]
if options.diagnostic:
    diagnostic_targets = ('lib/skywalker/NativeRunfilesIdentityObserverTest',)
    targets = list(diagnostic_targets)
if options.native_campaign:
    campaign_targets = ('skyframe/InvocationDependencyCampaignTest',)
    targets = list(campaign_targets)
records = []
only = set(options.only)
if only:
    targets = [target for target in targets if target in only]
    if set(targets) != only:
        raise ValueError('unknown selected target')
dest.mkdir(parents=True, exist_ok=False)
for target in targets:
    source = output_base / 'execroot/_main/bazel-out/k8-fastbuild/testlogs/src/test/java/com/google/devtools/build' / target
    copied = dest / target
    copied.mkdir(parents=True)
    row = {'target': target, 'files': {}}
    observed_runs = set()
    for path in sorted(source.rglob('*')):
        if path.name not in ('test.log', 'test.xml'):
            continue
        name = path.relative_to(source).as_posix()
        run_parts = [re.fullmatch(r'run_([1-9][0-9]*)_of_([1-9][0-9]*)', part)
                     for part in path.relative_to(source).parts[:-1]]
        run_parts = [match for match in run_parts if match]
        if options.runs_per_test is None:
            # Bazel leaves prior repeated-run directories beside the ordinary target XML.
            if run_parts:
                continue
        else:
            if len(run_parts) != 1 or int(run_parts[0][2]) != options.runs_per_test:
                continue
            run = int(run_parts[0][1])
            if not 1 <= run <= options.runs_per_test:
                raise ValueError('invalid repeated-run directory')
            if path.name == 'test.xml':
                observed_runs.add(run)
        if not path.is_file():
            continue
        (copied / name).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, copied / name)
        row['files'][name] = hashlib.sha256(path.read_bytes()).hexdigest()
    if options.runs_per_test is not None and observed_runs != set(range(1, options.runs_per_test + 1)):
        raise ValueError('missing repeated-run XML for ' + target)
    xmls = list(copied.rglob('test.xml'))
    if xmls:
        cases = [case for xml in xmls for case in ET.parse(xml).iter('testcase')]
        row['testcases'] = len(cases)
        row['failed_testcases'] = sum(bool(list(c.iter('failure'))) or bool(list(c.iter('error'))) for c in cases)
        row['failure_elements'] = sum(len(list(c.iter('failure'))) + len(list(c.iter('error'))) for c in cases)
        row['status'] = 'PASS' if row['failed_testcases'] == 0 else 'FAIL'
    else:
        row['status'] = 'NO_TEST_XML'
    records.append(row)
(dest / 'summary.json').write_text(json.dumps({'snapshot': label, 'output_base': str(output_base),
    'runs_per_test': options.runs_per_test, 'targets': records}, indent=2) + '\n')
print(json.dumps({'evidence': str(dest), 'output_base': str(output_base), 'targets': records}))
