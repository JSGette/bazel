"""Strict replay of bounded runfiles survey v3; never upgrades paging or heap claims."""
import json

PREFIX = 'SkyWalker runfiles-shape survey v3 '
QUOTAS = {'object_limit': 16384, 'edge_limit': 131072, 'depth_limit': 256,
          'entry_limit': 8192, 'path_character_limit': 2 << 20, 'class_limit': 64,
          'declared_workspace_bytes': 8 << 20}
COUNTERS = ('sequence', 'action_index', 'files_total', 'files_visited', 'trees_total',
    'trees_visited', 'filesets_total', 'filesets_visited', 'unique_objects', 'examined_edges',
    'maximum_depth', 'maximum_array_width', 'maximum_mapping_entries', 'paths_visited',
    'path_characters_examined', 'maximum_path_characters', 'maximum_path_segments',
    'opaque_boundaries', 'stored_sets', 'custom_suppliers', 'cycles')
COMPLETENESS = ('entry_census_complete', 'topology_complete', 'paths_complete', 'class_census_complete')
BOOLEANS = (*COMPLETENESS, 'text_truncated', 'truncated')
TEXT = {'repository': 96, 'package': 192, 'target': 192, 'stop': 32, 'scope': 192}
RECORD_FIELDS = {'type', 'classes', *COUNTERS, *BOOLEANS, *TEXT, *QUOTAS}
SUMMARY_COUNTERS = ('eligible', 'records', 'complete', 'truncated', 'budget_skipped',
                    'concurrency_skipped', 'record_limit_skipped', 'record_limit')
SUMMARY_FIELDS = {'type', 'scope', *SUMMARY_COUNTERS}
STOPS = {'none', 'interrupted', 'mapping_changed', 'edges', 'depth', 'cycle', 'objects',
         'parallel_counts', 'entries', 'path_characters'}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def integer(value, maximum=(1 << 63) - 1):
    require(type(value) is int and 0 <= value <= maximum, 'Invalid nonnegative integer')


def text(value, maximum, nullable=False):
    if nullable and value is None:
        return
    require(type(value) is str, 'Expected bounded text')
    # Native JSON escapes every non-ASCII UTF-16 code unit; count the same escaped quota.
    require(len(json.dumps(value, ensure_ascii=True)[1:-1]) <= maximum, 'Text quota exceeded')


def unique(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'Duplicate JSON field')
        result[key] = value
    return result


def validate_record(row):
    require(set(row) == RECORD_FIELDS and row['type'] == 'record', 'Record fields differ from v3')
    for name in COUNTERS:
        integer(row[name])
    for name in BOOLEANS:
        require(type(row[name]) is bool, 'Invalid completeness boolean')
    for name, maximum in TEXT.items():
        text(row[name], maximum, nullable=name in ('repository', 'package', 'target'))
    require(row['stop'] in STOPS, 'Unknown stop reason')
    for name, expected in QUOTAS.items():
        require(type(row[name]) is int and row[name] == expected, 'Survey quota changed')
    require(1 <= row['sequence'] <= 64, 'Sequence outside command quota')
    require(row['unique_objects'] <= row['object_limit']
            and row['examined_edges'] <= row['edge_limit']
            and row['path_characters_examined'] <= row['path_character_limit'], 'Work quota exceeded')
    require(row['maximum_depth'] <= 2 * row['depth_limit'] + 1, 'DAG depth exceeds survey bound')
    if row['maximum_depth'] > row['depth_limit']:
        require(row['stop'] == 'depth' and row['truncated'], 'Over-depth DAG was not truncated')
    entries = sum(row[k + '_visited'] for k in ('files', 'trees', 'filesets'))
    require(entries <= row['entry_limit'], 'Entry quota exceeded')
    for kind in ('files', 'trees', 'filesets'):
        require(row[kind + '_visited'] <= row[kind + '_total'], 'Visited entries exceed total')
    if row['entry_census_complete']:
        require(all(row[k + '_visited'] == row[k + '_total'] for k in ('files', 'trees', 'filesets')),
                'Complete entry census omitted entries')
    if row['topology_complete']:
        require(row['maximum_depth'] <= row['depth_limit'] and all(row[k] == 0 for k in
                ('opaque_boundaries', 'stored_sets', 'custom_suppliers', 'cycles')),
                'Complete topology contains an unexplored boundary')
    expected_truncation = not all(row[k] for k in COMPLETENESS) or row['text_truncated']
    require(row['truncated'] == expected_truncation, 'Truncation contradicts completeness')
    if not row['truncated']:
        require(row['stop'] == 'none', 'Complete record reports a stop')
    classes = row['classes']
    require(type(classes) is list and len(classes) <= row['class_limit'], 'Invalid class list')
    identities = set()
    for index, bucket in enumerate(classes):
        require(type(bucket) is dict and set(bucket) == {'index', 'name', 'native_loader', 'unique', 'metadata_entries'},
                'Class bucket fields differ')
        integer(bucket['index'], 63)
        require(bucket['index'] == index and type(bucket['native_loader']) is bool, 'Class index/loader differs')
        text(bucket['name'], 128)
        integer(bucket['unique'], row['object_limit'])
        integer(bucket['metadata_entries'], row['entry_limit'])
        # Equal binary names from distinct foreign loaders may be distinct classes; bucket index,
        # not the display name, is the declared local identity. Do not merge such buckets.
        require(index not in identities, 'Duplicate class identity')
        identities.add(index)
    unique_count = sum(bucket['unique'] for bucket in classes)
    metadata_count = sum(bucket['metadata_entries'] for bucket in classes)
    require(unique_count <= row['unique_objects'] and metadata_count <= entries, 'Class census overcounts')
    if row['class_census_complete']:
        require(unique_count == row['unique_objects'] and metadata_count == entries,
                'Complete class census omits objects or metadata entries')


def parse_survey(lines):
    """Accept an iterable of log lines; emission may reorder concurrent record sequences."""
    records, summary = [], None
    for line in lines:
        if PREFIX not in line:
            continue
        raw = line.split(PREFIX, 1)[1].rstrip('\r\n')
        require(len(PREFIX) + len(raw) <= 16384, 'Survey record exceeds wire bound')
        row = json.loads(raw, object_pairs_hook=unique,
                         parse_constant=lambda value: (_ for _ in ()).throw(ValueError(value)))
        require(type(row) is dict, 'Survey event is not an object')
        require(summary is None, 'Survey event follows summary')
        if row.get('type') == 'record':
            require(len(records) < 64, 'Too many survey records')
            validate_record(row)
            records.append(row)
        else:
            require(set(row) == SUMMARY_FIELDS and row.get('type') == 'summary', 'Invalid v3 summary')
            for name in SUMMARY_COUNTERS:
                integer(row[name])
            text(row['scope'], 192)
            require(row['record_limit'] == 64, 'Command record limit changed')
            summary = row
    require(summary is not None, 'Missing survey summary')
    require(sorted(row['sequence'] for row in records) == list(range(1, len(records) + 1)),
            'Missing or duplicate survey sequence')
    require(summary['records'] == len(records)
            and summary['complete'] == sum(not row['truncated'] for row in records)
            and summary['truncated'] == sum(row['truncated'] for row in records),
            'Summary does not reconcile with records')
    skipped = sum(summary[k] for k in ('budget_skipped', 'concurrency_skipped', 'record_limit_skipped'))
    require(summary['eligible'] == len(records) + skipped, 'Eligible observations are unaccounted for')
    if summary['record_limit_skipped']:
        require(len(records) == 64, 'Record limit skip without exhausted record quota')
    complete = summary['eligible'] > 0 and skipped == summary['truncated'] == 0
    return {'status': 'COMPLETE_SCOPED_CENSUS' if complete else 'INCOMPLETE_SCOPED_CENSUS',
            'records': sorted(records, key=lambda row: row['sequence']), 'summary': summary,
            'whole_object_closure': False, 'paging_coverage': False, 'heap_qualification': False,
            'performance_claim': False}
