from copy import deepcopy
import json
import unittest
import parse_configured_target_census_v1 as census


def signature(*fields):
    return ''.join(str(len(field.encode('utf-16-le', errors='surrogatepass')) // 2) + ':' + field
                   for field in fields)


def fixture():
    rows = [{'type': 'signature', 'signature': signature(*fields), 'observations': 1, 'actions': actions}
            for fields, actions in [
                (('completion', 'NativeValue'), 0), (('value', 'NativeValue'), 0),
                (('rule', 'probe', 'probe-key'), 2),
                (('provider', 'probe', 'probe-key', 'starlark', '', 'pkg', 'defs.bzl', 'ProbeInfo', 'Info'), 0)]]
    values = dict.fromkeys(census.COUNTERS, 0)
    for name in ('completedResults', 'observations', 'ruleObservations', 'completeRuleObservations',
                 'providerEntries', 'inspectedProviders'):
        values[name] = 1
    values.update(signatures=4, overflow=False, closed=True)
    rows.append({'type': 'summary', 'counters': 'Snapshot[' + ', '.join(
        key + '=' + (str(value).lower() if type(value) is bool else str(value))
        for key, value in values.items()) + ']', 'reservation_bytes': 8 << 20})
    return rows


def lines(rows):
    return ['INFO: ' + census.PREFIX + json.dumps(row) for row in rows]


class CensusTest(unittest.TestCase):
    def test_complete_scalar_report_is_explicitly_not_provider_serialization(self):
        result = census.parse(lines(fixture()))
        self.assertEqual(result['summary']['providerEntries'], 1)
        self.assertFalse(result['serialized_provider_coverage_claim'])
        self.assertFalse(result['heap_qualification'])

    def test_java_utf16_lengths_and_json_escaping_round_trip(self):
        for text in ('quoted"\\\n', '\U0001f600', '\ud800', 'x' * 512):
            value = signature('provider', 'probe', 'key', 'legacy', text, 'Payload')
            encoded = json.loads(json.dumps(value))
            self.assertEqual(census.fields(encoded)[4], text)
        with self.assertRaises(ValueError):
            census.fields(signature('provider', 'probe', 'key', 'legacy', 'x' * 513, 'Payload'))

    def test_incomplete_or_malformed_reports_fail_closed(self):
        changes = [lambda r: r.pop(), lambda r: r.append(deepcopy(r[0])),
                   lambda r: r.insert(0, deepcopy(r[0])),
                   lambda r: r[0].update(observations=True),
                   lambda r: r[0].update(actions=1),
                   lambda r: r[0].update(unknown=0),
                   lambda r: r[0].update(observations=2),
                   lambda r: r[-1].update(reservation_bytes=0),
                   lambda r: r[3].update(signature=signature('provider', 'probe', 'key', 'unknown', 'X', 'Y'))]
        for counter in ('omittedProviders', 'unknownKeys', 'invalidNativeValues', 'truncatedSignatures', 'budgetSkipped'):
            changes.append(lambda r, key=counter: r[-1].update(counters=r[-1]['counters'].replace(key + '=0', key + '=1')))
        for old, new in (('closed=true', 'closed=false'), ('overflow=false', 'overflow=true'),
                         ('signatures=4', 'signatures=3'), ('observations=1', 'observations=01'),
                         ('providerEntries=1', 'providerEntries=9223372036854775808')):
            changes.append(lambda r, old=old, new=new: r[-1].update(counters=r[-1]['counters'].replace(old, new)))
        for change in changes:
            rows = fixture()
            change(rows)
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                census.parse(lines(rows))

    def test_duplicate_json_and_noncanonical_length_are_rejected(self):
        encoded = lines(fixture())
        encoded[0] = encoded[0].replace('"observations": 1', '"observations": 1, "observations": 1')
        with self.assertRaises(ValueError):
            census.parse(encoded)
        for value in ('04:rule1:x1:y', '4:rule1:x2:y', '4:rule1:x1:y0:'):
            with self.subTest(value=value), self.assertRaises(ValueError):
                census.fields(value)


if __name__ == '__main__':
    unittest.main()
