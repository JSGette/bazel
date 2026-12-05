"""Bind native page coverage to captured physical SQLite rows; leave all M3 gates unchanged."""
import argparse
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import re
import struct
import parse_runfiles_admission_v1 as admission
import parse_runfiles_page_coverage_v1 as coverage
import record_runfiles_profile_checkpoint as status_io

WORK = Path(__file__).resolve().parent
STATUS = WORK.parent / 'outputs/SkyWalker-status.json'


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


def chunk(data, children=()):
    return hashlib.sha256(b'SkyWalkerChunkV1' + struct.pack('>ii', len(data), len(children))
        + b''.join(bytes.fromhex(c) for c in children) + data).hexdigest()


def build_entry(name, status):
    coverage.require(re.fullmatch(r'[a-zA-Z0-9-]+', name) is not None, 'Invalid cohort')
    root = WORK / 'results/skywalker-m3-wide-three' / name
    saved = root / 'candidate_action_paging_zero-capture'
    original = status['post_checkpoint_prototypes']['wide_configured_target_census_attempts'][name]
    coverage.require(original['exact_three_upstream_output_bytes'] and original['replayed_error'] is None,
                     'Requires an already recorded successful complete census')
    coverage.require(sha(saved / 'capture.json') == original['capture_sha256']
                     and sha(saved / 'assessment.json') == original['assessment_sha256'],
                     'Original capture binding differs')
    index = read(saved / 'capture.json')
    console = saved / 'run/console.log'
    coverage.require(sha(console) == index['files']['run/console.log']['sha256'], 'Console changed')
    with console.open(encoding='utf-8') as stream:
        rows = coverage.parse_console(stream)
    measured = []
    with console.open(encoding='utf-8') as stream:
        while line := stream.readline(coverage.MAX_LINE + 1):
            coverage.require(len(line) <= coverage.MAX_LINE, 'Oversized log line')
            if admission.MARKER in line:
                measured.append(admission.parse_record(line)['measurement'])
    coverage.require(len(measured) == 1, 'Missing or duplicate admission report')
    result = coverage.wide_observation(rows, measured[0])
    live = root / 'live-rich-pages'
    capture = read(live / 'capture.json')
    coverage.require(len(capture['pages']) == 23, 'Incomplete physical page capture')
    physical = []
    for row in rows:
        semantic = 'action-page:' + str(row['generation'])
        record = capture['pages'][semantic]
        stem = semantic.replace(':', '-')
        coverage.require(record['payload'] == stem + '.bin' and record['binding'] == stem + '.binding',
                         'Unexpected page path')
        payload, binding = live / record['payload'], live / record['binding']
        coverage.require(payload.stat().st_size == row['encoded_bytes'] == record['bytes'] <= 4 << 20
                         and binding.stat().st_size <= 16384, 'Bounded record size differs')
        coverage.require(sha(payload) == row['candidate'] == record['raw_sha256']
                         and sha(binding) == record['binding_sha256'], 'Physical bytes differ from native page')
        data, binding_data = payload.read_bytes(), binding.read_bytes()
        coverage.require(chunk(data) == record['value_digest']
                         and chunk(binding_data, [record['value_digest']]) == record['certificate_digest'],
                         'Typed chunk digests differ')
        fields = binding_data.decode('utf-8').split('\n')
        coverage.require(len(fields) == 9 and fields[0] == 'SkyWalkerActionPayloadBindingV2'
                         and fields[1] == record['snapshot'] and fields[2] == str(row['generation'])
                         and fields[3] == record['codec'] and fields[4] == row['native_key']
                         and fields[5] == 'RunfilesPublicationV1' and fields[6] == str(row['page_id'])
                         and fields[7] == row['candidate'] and re.fullmatch('[0-9a-f]{64}', fields[8]),
                         'Exact native page binding differs')
        snippets = [s.decode('ascii') for s in re.findall(rb'[\x20-\x7e]{8,512}', data[:4096])[:12]]
        coverage.require(snippets == record['printable_snippets'], 'Diagnostic snippet differs')
        physical.append({'page_id': row['page_id'], 'semantic_key': semantic,
                         'payload': record['payload'], 'payload_sha256': sha(payload),
                         'binding': record['binding'], 'binding_sha256': sha(binding),
                         'bytes': record['bytes'], 'restored': row['restored'],
                         'printable_snippets': snippets,
                         'snippet_scope': 'Raw bounded printable hints, not decoded native labels'})
    return dict(result, status='NATIVE_PAGE_COVERAGE_BOUND_TO_PHYSICAL_RECORDS',
                source_revision=original['source_revision'], source_snapshot=original['source_snapshot'],
                console_sha256=sha(console), source_assessment_sha256=original['assessment_sha256'],
                live_capture_sha256=sha(live / 'capture.json'), physical_records=physical,
                concurrent_read_only_sqlite_diagnostic=True, performance_claim=False,
                heap_qualification=False, native_decode_claim=False,
                helpers={p.name: sha(p) for p in (Path(__file__), Path(coverage.__file__))})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('name')
    parser.add_argument('--record', action='store_true')
    args = parser.parse_args()
    before = STATUS.read_bytes()
    status = json.loads(before)
    entry = build_entry(args.name, status)
    if args.record:
        path = WORK / 'results/skywalker-m3-wide-three' / args.name / 'page-coverage-observations.json'
        if path.exists():
            coverage.require(read(path) == entry, 'Existing observations differ')
        else:
            with path.open('x') as output:
                json.dump(entry, output, indent=2)
                output.write('\n')
        updated = deepcopy(status)
        saved = dict(entry, evidence='../' + path.relative_to(WORK.parent).as_posix(), evidence_sha256=sha(path))
        attempts = updated['post_checkpoint_prototypes'].setdefault('wide_runfiles_page_coverage', {})
        coverage.require(args.name not in attempts or attempts[args.name] == saved, 'Existing status differs')
        attempts[args.name] = saved
        status_io.write_status(before, updated)
    print(json.dumps({'status': entry['status'], 'published_pages': entry['published_pages'],
                      'first_restored_pages': entry['first_restored_pages'],
                      'unrestored': [r['page_id'] for r in entry['unrestored_pages']],
                      'recorded': args.record, 'qualification': 'M3_HOLD'}))


if __name__ == '__main__':
    main()
