"""Strictly assess the bounded scalar census; never claim serialized provider coverage."""
import json
import re

PREFIX = 'SKYWALKER_CONFIGURED_TARGET_CENSUS '
LONG_MAX = 2**63 - 1
COUNTERS = ('completedResults observations ruleObservations completeRuleObservations providerEntries '
            'inspectedProviders omittedProviders unknownKeys uninspectedValues invalidNativeValues '
            'truncatedSignatures budgetSkipped signatures overflow closed').split()


def require(value, message):
    if not value:
        raise ValueError(message)


def unsigned(value):
    return type(value) is int and 0 <= value <= LONG_MAX


def unique_object(pairs):
    value = {}
    for key, item in pairs:
        require(key not in value, 'Duplicate census JSON key')
        value[key] = item
    return value


def fields(signature):
    require(type(signature) is str, 'Signature must be text')
    raw = signature.encode('utf-16-le', errors='surrogatepass')
    require(len(raw) <= 4096, 'Signature exceeds its declared character bound')
    # Java String lengths count UTF-16 code units, including surrogate pairs.
    units = [int.from_bytes(raw[i:i + 2], 'little') for i in range(0, len(raw), 2)]
    result, cursor = [], 0
    while cursor < len(units):
        start = cursor
        while cursor < len(units) and 48 <= units[cursor] <= 57:
            cursor += 1
        require(0 < cursor - start <= 3 and cursor < len(units) and units[cursor] == 58,
                'Invalid signature length prefix')
        digits = ''.join(chr(c) for c in units[start:cursor])
        require(digits == str(int(digits)), 'Noncanonical signature length')
        length = int(digits)
        cursor += 1
        require(length <= 512 and cursor + length <= len(units), 'Truncated or oversized signature field')
        result.append(raw[2 * cursor:2 * (cursor + length)].decode('utf-16-le', errors='surrogatepass'))
        cursor += length
        require(len(result) <= 9, 'Too many signature fields')
    require(result and result[0] in ('completion', 'value', 'rule', 'provider'), 'Unknown signature kind')
    count = {'completion': 2, 'value': 2, 'rule': 3}.get(result[0])
    if count is None:
        require(len(result) >= 4, 'Provider signature is incomplete')
        count = {'class': 6, 'legacy': 6, 'builtin': 7, 'starlark': 9, 'unknown': 6}.get(result[3])
    require(count is not None and len(result) == count, 'Signature schema differs')
    return result


def counters(text):
    require(type(text) is str and text.startswith('Snapshot[') and text.endswith(']'),
            'Census summary schema differs')
    pairs = text[9:-1].split(', ')
    require(len(pairs) == len(COUNTERS), 'Census summary counter count differs')
    result = {}
    for name, pair in zip(COUNTERS, pairs):
        require(pair.startswith(name + '='), 'Census counter order/name differs')
        value = pair[len(name) + 1:]
        if name in ('overflow', 'closed'):
            require(value in ('true', 'false'), 'Invalid census boolean')
            result[name] = value == 'true'
        else:
            require(re.fullmatch(r'0|[1-9][0-9]{0,18}', value) is not None,
                    'Invalid census integer')
            result[name] = int(value)
            require(unsigned(result[name]), 'Census integer overflow')
    return result


def parse(lines):
    records, summary, signatures = [], None, set()
    totals = dict.fromkeys(('completion', 'value', 'rule', 'provider'), 0)
    for line in lines:
        line = line.removesuffix('\n').removesuffix('\r')
        if line.startswith('INFO: '):
            line = line[6:]
        if not line.startswith(PREFIX):
            continue
        require(summary is None, 'Census records appeared after summary')
        require(len(line) <= 16384, 'Census record exceeds fixed text bound')
        record = json.loads(line[len(PREFIX):], object_pairs_hook=unique_object)
        require(type(record) is dict, 'Census record must be an object')
        if record.get('type') == 'summary':
            require(set(record) == {'type', 'counters', 'reservation_bytes'}, 'Unknown summary fields')
            require(type(record['reservation_bytes']) is int and record['reservation_bytes'] == 8 << 20,
                    'Census reservation was not admitted')
            summary = counters(record['counters'])
        else:
            require(record.get('type') == 'signature'
                    and set(record) == {'type', 'signature', 'observations', 'actions'},
                    'Unknown signature record fields')
            require(len(records) < 1024, 'Census record count exceeds bound')
            key = record['signature']
            decoded = fields(key)
            require(key not in signatures, 'Duplicate signature record')
            signatures.add(key)
            require(unsigned(record['observations']) and record['observations'] > 0
                    and unsigned(record['actions']), 'Invalid signature counters')
            require(decoded[0] == 'rule' or record['actions'] == 0, 'Non-rule action count')
            totals[decoded[0]] += record['observations']
            require(unsigned(totals[decoded[0]]), 'Signature total overflow')
            records.append(dict(record, fields=decoded))
    require(summary is not None, 'Missing census summary')
    require(summary['closed'] and not summary['overflow'], 'Census was not closed or overflowed')
    require(all(summary[name] == 0 for name in ('omittedProviders', 'unknownKeys', 'invalidNativeValues',
                'truncatedSignatures', 'budgetSkipped')), 'Census is incomplete')
    require(summary['signatures'] == len(records), 'Signature count differs')
    for kind, counter in (('completion', 'completedResults'), ('value', 'observations'),
                          ('rule', 'ruleObservations'), ('provider', 'providerEntries')):
        require(totals[kind] == summary[counter], 'Signature and summary totals differ')
    require(summary['observations'] > 0 and summary['ruleObservations'] > 0
            and summary['completedResults'] >= summary['observations'], 'No fresh native rule coverage')
    require(summary['completeRuleObservations'] == summary['ruleObservations']
            and summary['providerEntries'] == summary['inspectedProviders']
            and summary['uninspectedValues'] == summary['observations'] - summary['ruleObservations'],
            'Native inspection totals differ')
    require(all(row['fields'][0] != 'provider' or row['fields'][3] != 'unknown' for row in records),
            'Unknown provider key was recorded')
    return {'status': 'COMPLETE_FRESH_FACTORY_SCALAR_CENSUS_PASS', 'summary': summary,
            'signatures': records, 'provider_fields_inspected': False,
            'serialized_provider_coverage_claim': False, 'heap_qualification': False}
