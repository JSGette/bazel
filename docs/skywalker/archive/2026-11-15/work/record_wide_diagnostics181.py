"""Record the sealed wide diagnostic observation without promoting milestone claims."""
from collections import Counter
from copy import deepcopy
import hashlib
import json
import os
from pathlib import Path
import tempfile
import update_invocation_status as proof


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


root = proof.WORK / 'results/skywalker-m3-wide-three/fff4f823-diagnostics-v2'
folder = root / 'candidate_action_paging_zero-capture'
binding_path = root / 'run-binding.json'
assessment_path = folder / 'assessment.json'
capture_path = folder / 'capture.json'
binding = proof.read_json(binding_path)
assessment = proof.read_json(assessment_path)
capture = proof.read_json(capture_path)
assert binding['status'] == 'RUN_BINDING_PASS' and not binding['active_owned_processes']
assert binding['assessment_sha256'] == capture['assessment_sha256'] == sha(assessment_path)
assert binding['capture_sha256'] == sha(capture_path)
assert binding['bundle_sha256'] == assessment['bundle_sha256']
assert binding['source_revision'] == assessment['source_revision']
assert binding['verifier_sha256'] == sha(proof.WORK / 'verify_wide_diagnostic_binding.py')
assert assessment['status'] == 'EXACT_OUTPUTS_AND_BOUNDED_DIAGNOSTICS_PASS'
assert assessment['exact_output_equality'] and assessment['returncode'] == 0
assert assessment['registered_status'] == 'REGISTERED_CAPABILITY_PASS'
for relative, identity in capture['files'].items():
    path = proof.child(folder, relative)
    assert path.stat().st_size == identity['bytes']
    assert sha(path) == identity['sha256'] == binding['captured_files'][relative]
diagnostics = assessment['diagnostics']
records = [row['payload'] for row in diagnostics['records']]
snapshot = assessment['activation']['parsed_action_payload_snapshot']
assert len(records) == snapshot['unsupportedValues'] == 26
assert not snapshot['failures'] and all(value == 0 for name, value in snapshot.items()
                                      if name.lower().endswith('failures'))
runfiles = [row for row in records if row['mnemonic'] == 'RunfilesTree']
symlinks = [row for row in records if row['mnemonic'] == 'UnresolvedSymlink']
assert len(runfiles) == 23 and len(symlinks) == 3
assert all(row['inner']['mapping_cache_enabled'] for row in runfiles)
counts = dict(sorted(Counter(row['inner']['files'] for row in runfiles).items()))
assert counts == {3: 14, 4: 3, 11: 1, 34: 1, 65: 1, 1925: 1, 1926: 1, 1928: 1}
assert all(not row['truncated'] and row['rich_class'] is None and
           row['samples'] == [{'artifact_class':
               'com.google.devtools.build.lib.actions.Artifact$UnresolvedSymlinkArtifact',
               'kind': 'file', 'metadata_class':
               'com.google.devtools.build.lib.actions.FileArtifactValue$UnresolvedSymlinkArtifactValue'}]
           for row in symlinks)
entry = {
    'status': assessment['status'], 'source_revision': binding['source_revision'],
    'binary_sha256': binding['binary_sha256'], 'bundle_sha256': binding['bundle_sha256'],
    'assessment': proof.link(assessment_path), 'assessment_sha256': sha(assessment_path),
    'capture': proof.link(capture_path), 'capture_sha256': sha(capture_path),
    'run_binding': proof.link(binding_path), 'run_binding_sha256': sha(binding_path),
    'exact_outputs': assessment['executables'],
    'pager_snapshot': snapshot, 'diagnostic_summary': diagnostics['summary'],
    'truncated_record_sequences': diagnostics['truncated_record_sequences'],
    'runfiles_file_count_distribution': counts,
    'runfiles_mapping_cache_enabled': 23,
    'unresolved_symlink_actions': [row['action_label'] for row in symlinks],
    'historical_comparison': {
        'previous_binary_revision': 'f862b1ba782f48a734f89d849104ee4006335ae5',
        'previous_unsupported_attempts': 158, 'current_unsupported_attempts': 26,
        'scope': 'Separate sealed capability runs; not a paired performance comparison.',
    },
    'qualification': 'M3_HOLD', 'performance_claim': False,
    'limits': [
        'One fresh capability run; exact executable bytes and explicit version commands only.',
        'The 23 runfiles trees remain unsupported by production action paging.',
        'Bounded inner samples omit 5853 entries and cannot establish complete inner-class coverage.',
        'The later standalone adapter excludes mapping-cache-enabled trees and files beyond its finite limits.',
        'Synchronous cold-read counters count observations, not physical I/O.',
        'No native graph closure, total residency, restart reuse, durability or timing qualification.',
        'This record preserves the existing source, validation-binary and packaged-binary provenance.',
    ],
}
before = proof.STATUS.read_bytes()
status = json.loads(before)
protected = deepcopy(status)
status['post_checkpoint_prototypes']['wide_inner_diagnostics181'] = entry
status['latest_evidence']['fresh_wide_diagnostics'] = entry['assessment']
assert all(status[name] == value for name, value in protected.items()
           if name not in ('post_checkpoint_prototypes', 'latest_evidence'))
with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', newline='\n', dir=proof.STATUS.parent,
        prefix='.SkyWalker-status-', suffix='.tmp', delete=False) as stream:
    temporary = Path(stream.name)
    json.dump(status, stream, indent=2)
    stream.write('\n')
assert proof.STATUS.read_bytes() == before
os.replace(temporary, proof.STATUS)
print(json.dumps({'status': entry['status'], 'unsupported': 26, 'outputs_equal': True,
                  'qualification': entry['qualification']}))
