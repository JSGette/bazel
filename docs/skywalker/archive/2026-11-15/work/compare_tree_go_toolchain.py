"""Compare recorded tree-paging Go toolchain evidence with its pinned upstream control."""
from collections import Counter
from pathlib import Path
import json

root = Path(__file__).resolve().parent / 'results/skywalker-m3-tests'
upstream = root / 'upstream-v2-toolchain-attestation'
candidate = root / 'candidate-c0a5c4c4-tree-zero-toolchain-attestation'


def read(path):
    return json.loads(path.read_text())


def files(rows):
    return sorted((Path(row['path']).name, row.get('sha256'), row.get('missing', False))
                  for row in rows)


def inputs(folder):
    return sorted((row['relative_path'], row['recorded_digest']['hash'])
                  for row in read(folder / 'recorded-sdk-inputs.json'))


def commands(folder):
    return Counter(json.dumps({key: row.get(key) for key in
        ('mnemonic', 'targetLabel', 'commandArgs', 'environmentVariables')}, sort_keys=True)
        for row in read(folder / 'recorded-go-actions.json'))


left, right = read(upstream / 'attestation.json'), read(candidate / 'attestation.json')
report = {
    'candidate_revision': 'c0a5c4c48e95349e6c477799171d20549b38876f',
    'go_archive_same': left['sdk']['archive_file']['sha256'] == right['sdk']['archive_file']['sha256'],
    'sdk_recorded_inputs_same': inputs(upstream) == inputs(candidate),
    'native_generated_config_basename_hash_multiset_same': files(left['native_config_files']) == files(right['native_config_files']),
    'native_tool_basename_hash_multiset_same': files(left['native_tools_after_run']) == files(right['native_tools_after_run']),
    'native_header_snapshot_same': left['header_manifest']['sha256'] == right['header_manifest']['sha256'],
    'runtime_candidate_basename_hash_multiset_same': files(left['runtime_candidates_after_run']) == files(right['runtime_candidates_after_run']),
    'go_command_environment_multiset_same': commands(upstream) == commands(candidate),
    'action_mnemonics_same': left['action_mnemonics'] == right['action_mnemonics'],
    'scope': 'Recorded SDK and action contexts, partly post-run native tool/header inventory; not immutable sysroot admission or file-open coverage.',
    'performance_claim': False, 'qualification': 'M3_HOLD'}
with (root / 'candidate-c0a5c4c4-toolchain-comparison.json').open('x') as output:
    json.dump(report, output, indent=2)
    output.write('\n')
print(json.dumps(report))
