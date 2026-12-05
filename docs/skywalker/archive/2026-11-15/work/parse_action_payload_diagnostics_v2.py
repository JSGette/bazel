"""Bounded action-payload diagnostic protocol parser; no capture or filesystem access.

The optional inner description reports sampled resident object shapes only. Neither a
native_tree flag nor cache_relation proves codec applicability, ownership, or cache validity.
Legacy records remain accepted under their original exact sampling contract.
"""
import json

PREFIX = 'SkyWalker action-payload rejection '
QUOTAS = {'key_function': 96, 'key_class': 96, 'key_label': 192, 'action_label': 192,
          'configuration': 96, 'mnemonic': 96, 'value_class': 128, 'rich_class': 128}
RUNFILES_VALUE_CLASS = 'com.google.devtools.build.lib.actions.RunfilesArtifactValue'
RUNFILES_TREE_CLASS = 'com.google.devtools.build.lib.analysis.RunfilesSupport$RunfilesTreeImpl'
INNER_FIELDS = {'kind', 'files', 'trees', 'filesets', 'parallel_counts_match', 'tree_class',
                'native_tree', 'samples', 'sampled', 'unsampled', 'truncated'}
NATIVE_FIELDS = {'exec_path_chars', 'build_links', 'mapping_cache_enabled', 'symlink_mode',
                 'repo_manifest_class', 'origin_root_type', 'origin_root_exec_chars',
                 'default_supplier', 'workspace_chars'}
DEFAULT_FIELDS = {'conflict_policy', 'sets', 'cache_relation', 'cache_union_check'}
SET_FIELDS = {'storage', 'empty', 'singleton', 'depth', 'order', 'owner_class', 'index', 'top_slots'}
INNER_SAMPLE_FIELDS = {'kind', 'index', 'artifact_class', 'metadata_class', 'owner_class',
                       'owner_state'}
ORDERS = {'STABLE_ORDER', 'COMPILE_ORDER', 'LINK_ORDER', 'NAIVE_LINK_ORDER'}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def no_duplicate_keys(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, 'duplicate JSON field: ' + key)
        result[key] = value
    return result


def loads(text):
    return json.loads(text, object_pairs_hook=no_duplicate_keys)


def integer(value, minimum=0):
    return type(value) is int and minimum <= value <= 2**63 - 1


def native_int(value):
    return integer(value) and value <= 2**31 - 1


def encoded_size(value):
    # Match Java RecordBuilder: controls/non-ASCII use UTF-16 escapes, never short escapes.
    return sum(2 if char in ('"', '\\') else 1 if 32 <= ord(char) <= 126
               else 6 if ord(char) <= 65535 else 12 for char in value)


def bounded_string(value, quota, nullable=False):
    return (nullable and value is None) or isinstance(value, str) and encoded_size(value) <= quota


def validate_set(value):
    require(isinstance(value, dict) and set(value) == SET_FIELDS, 'unexpected inner set fields')
    require(all(type(value[key]) is bool for key in ('storage', 'empty', 'singleton')),
            'invalid inner set flags')
    require(native_int(value['depth']) and native_int(value['index']),
            'invalid inner set depth or index')
    require(bounded_string(value['order'], 16) and value['order'] in ORDERS,
            'unknown inner set order')
    require(bounded_string(value['owner_class'], 96, nullable=True),
            'inner set owner class exceeds quota')
    require(value['top_slots'] is None or native_int(value['top_slots']),
            'invalid inner set top slot count')
    require((value['top_slots'] is None) == value['storage'],
            'inner set storage and top slots disagree')


def validate_inner(inner, outer_samples):
    require(isinstance(inner, dict), 'inner diagnostic must be an object')
    require(type(inner.get('native_tree')) is bool, 'invalid native tree flag')
    fields = INNER_FIELDS | (NATIVE_FIELDS if inner['native_tree'] else set())
    if inner['native_tree']:
        require(type(inner.get('default_supplier')) is bool, 'invalid default supplier flag')
        if inner['default_supplier']:
            fields |= DEFAULT_FIELDS
    require(set(inner) == fields, 'unexpected inner diagnostic fields')
    require(inner['kind'] == 'runfiles', 'unknown inner diagnostic kind')
    require(all(native_int(inner[key]) for key in ('files', 'trees', 'filesets')),
            'invalid inner artifact counts')
    require(type(inner['parallel_counts_match']) is bool and type(inner['truncated']) is bool,
            'invalid inner diagnostic flags')
    require(bounded_string(inner['tree_class'], 96), 'inner tree class exceeds quota')
    require((inner['tree_class'] == RUNFILES_TREE_CLASS) == inner['native_tree'],
            'native tree flag disagrees with exact tree class')
    if inner['native_tree']:
        require(all(native_int(inner[key]) for key in ('exec_path_chars', 'workspace_chars')),
                'invalid inner path/workspace character counts')
        require(all(type(inner[key]) is bool for key in ('build_links', 'mapping_cache_enabled')),
                'invalid inner native tree flags')
        require(bounded_string(inner['symlink_mode'], 16)
                and inner['symlink_mode'] in {'CREATE', 'SKIP'}, 'unknown inner symlink mode')
        require(bounded_string(inner['repo_manifest_class'], 96, nullable=True),
                'inner repository manifest class exceeds quota')
        require(bounded_string(inner['origin_root_type'], 16, nullable=True)
                and inner['origin_root_type'] in {None, 'MAIN_SOURCE', 'EXTERNAL_SOURCE', 'OUTPUT'},
                'unknown inner originating root type')
        require(inner['origin_root_exec_chars'] is None
                or native_int(inner['origin_root_exec_chars']), 'invalid inner root path count')
        require((inner['origin_root_type'] is None) == (inner['origin_root_exec_chars'] is None),
                'inner originating root fields disagree')
        if inner['default_supplier']:
            require(bounded_string(inner['conflict_policy'], 8)
                    and inner['conflict_policy'] in {'WARN', 'ERROR'}, 'unknown conflict policy')
            sets = inner['sets']
            require(isinstance(sets, dict) and set(sets) == {'artifacts', 'symlinks', 'root_symlinks', 'cached'},
                    'unexpected inner nested-set fields')
            for key in ('artifacts', 'symlinks', 'root_symlinks'):
                validate_set(sets[key])
            if sets['cached'] is not None:
                validate_set(sets['cached'])
            require(isinstance(inner['cache_relation'], str)
                    and inner['cache_relation'] in {'absent', 'same_as_artifacts', 'distinct'},
                    'unknown cache relation')
            require((inner['cache_relation'] == 'absent') == (sets['cached'] is None),
                    'cache relation disagrees with cached descriptor')
            require(inner['cache_union_check'] == 'not_performed', 'unexpected cache validation claim')
    samples = inner['samples']
    require(isinstance(samples, list) and len(samples) + outer_samples <= 8,
            'shared diagnostic sample cap exceeded')
    require(native_int(inner['sampled']) and inner['sampled'] == len(samples),
            'inner sampled count differs')
    total = inner['files'] + inner['trees'] + inner['filesets']
    require(integer(inner['unsampled']) and inner['unsampled'] == total - len(samples),
            'inner unsampled count differs')
    require(not inner['unsampled'] or inner['truncated'], 'inner omissions lack truncation flag')
    # At most eight samples; never enumerate the possibly large declared input counts.
    order = []
    for index in range(len(samples)):
        for kind, count_key in (('file', 'files'), ('tree', 'trees'), ('fileset', 'filesets')):
            if index < inner[count_key]:
                order.append((kind, index))
        if len(order) >= len(samples):
            break
    require(len(order) >= len(samples), 'inner samples exceed artifact counts')
    for sample, expected in zip(samples, order):
        require(isinstance(sample, dict) and set(sample) == INNER_SAMPLE_FIELDS,
                'unexpected inner sample fields')
        require(native_int(sample['index']) and (sample['kind'], sample['index']) == expected,
                'inner sample round-robin order differs')
        require(all(bounded_string(sample[key], 96) for key in ('artifact_class', 'metadata_class'))
                and bounded_string(sample['owner_class'], 96, nullable=True),
                'inner sample class exceeds quota')
        require(isinstance(sample['owner_state'], str)
                and sample['owner_state'] in {'source', 'generated', 'unassigned', 'uninspected'},
                'unknown inner sample owner state')
    return inner['unsampled']


def parse_diagnostics(console):
    records, summaries = [], []
    for line_number, line in enumerate(console.splitlines(), 1):
        if PREFIX not in line:
            continue
        require(line.count(PREFIX) == 1, 'multiple diagnostics on one console line')
        payload = line.split(PREFIX, 1)[1]
        require(len(PREFIX + payload) <= 4096 and payload.isascii(),
                'diagnostic exceeds ASCII character bound')
        item = loads(payload)
        require(isinstance(item, dict), 'diagnostic must be a JSON object')
        if item.get('type') == 'summary':
            require(set(item) == {'type', 'records', 'omitted', 'limit'}, 'unexpected summary fields')
            require(integer(item['records']) and item['records'] <= 64
                    and integer(item['omitted']) and item['limit'] == 64,
                    'invalid diagnostic summary counters')
            summaries.append({'line': line_number, 'payload': item})
            continue
        require(item.get('type') == 'record', 'unknown diagnostic record type')
        fields = set(QUOTAS) | {'type', 'sequence', 'action_index', 'file_outputs', 'tree_outputs',
                               'samples', 'truncated'}
        if 'inner' in item:
            fields.add('inner')
        require(set(item) == fields, 'unexpected diagnostic record fields')
        require(integer(item['sequence'], 1) and item['sequence'] <= 64
                and integer(item['action_index']) and integer(item['file_outputs'])
                and integer(item['tree_outputs']) and type(item['truncated']) is bool,
                'invalid diagnostic record scalars')
        for key, quota in QUOTAS.items():
            require(bounded_string(item[key], quota, nullable=True),
                    'diagnostic field exceeds escaped quota: ' + key)
        samples = item['samples']
        require(isinstance(samples, list) and len(samples) <= 8, 'diagnostic sample cap exceeded')
        require(all(isinstance(sample, dict) for sample in samples), 'diagnostic samples must be objects')
        expected_files = min(item['file_outputs'], 8)
        expected_trees = min(item['tree_outputs'], 8 - expected_files)
        expected = ['file'] * expected_files + ['tree'] * expected_trees
        if 'inner' in item:
            require(item['rich_class'] == RUNFILES_VALUE_CLASS,
                    'inner diagnostic requires the exact runfiles value class')
            expected = expected[:len(samples)]
        require([sample.get('kind') for sample in samples] == expected,
                'diagnostic sample cardinality or ordering differs')
        for sample in samples:
            require(set(sample) == {'kind', 'artifact_class', 'metadata_class'}, 'unexpected sample fields')
            require(all(bounded_string(sample[key], 128) for key in ('artifact_class', 'metadata_class')),
                    'diagnostic sample field exceeds escaped quota')
        omitted = item['file_outputs'] + item['tree_outputs'] - len(samples)
        require(not omitted or item['truncated'], 'omitted samples lack truncation flag')
        inner_omitted = 0
        if 'inner' in item:
            inner_omitted = validate_inner(item['inner'], len(samples))
            require(not item['inner']['truncated'] or item['truncated'],
                    'inner truncation lacks outer truncation flag')
        require(len(records) < 64, 'diagnostic record cap exceeded')
        records.append({'line': line_number, 'payload': item, 'omitted_output_samples': omitted,
                        'omitted_inner_samples': inner_omitted})
    require(len(summaries) == 1, 'expected exactly one command diagnostic summary')
    summary = summaries[0]['payload']
    require(len(records) == summary['records'], 'diagnostic record count differs from summary')
    require(sorted(row['payload']['sequence'] for row in records) == list(range(1, len(records) + 1)),
            'diagnostic sequence numbers are missing or repeated')
    require(all(row['line'] < summaries[0]['line'] for row in records), 'record follows command summary')
    require(summary['omitted'] == 0 or summary['records'] == 64, 'omission before record cap')
    return {'records': records, 'summary': summary, 'summary_line': summaries[0]['line'],
            'record_arrival_sequences': [row['payload']['sequence'] for row in records],
            'truncated_record_sequences': [row['payload']['sequence'] for row in records
                                           if row['payload']['truncated']],
            'omitted_output_samples': sum(row['omitted_output_samples'] for row in records),
            'omitted_inner_samples': sum(row['omitted_inner_samples'] for row in records),
            'omitted_counter_saturated': summary['omitted'] == 2**63 - 1}
