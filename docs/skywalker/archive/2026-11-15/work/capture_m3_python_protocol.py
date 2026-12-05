"""Run the frozen mirror's three M3 protocol suites and preserve structured results."""
from pathlib import Path
import hashlib
import json
import sys
import unittest

label = sys.argv[1]
assert label.isalnum()
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
scripts = Path('/mnt/skywalker-20261113/candidate-source/scripts/skywalker')
sys.path.insert(0, str(scripts))
destination = work / 'results/skywalker-paging' / (label + '-python-protocol')
destination.mkdir(exist_ok=False)
suite = unittest.defaultTestLoader.loadTestsFromNames(
    ['test_m3_wide_three', 'test_m3_normalizer', 'test_workload_cache'])
with (destination / 'test.log').open('x') as stream:
    result = unittest.TextTestRunner(stream=stream, verbosity=2).run(suite)
files = {name: hashlib.sha256((scripts / name).read_bytes()).hexdigest() for name in (
    'workload_smoke.py', 'm3_wide_three.py', 'test_m3_wide_three.py',
    'workload_cache.py', 'test_workload_cache.py', 'm3_normalizer.py', 'test_m3_normalizer.py')}
row = {'target': 'M3 Python protocol suites', 'testcases': result.testsRun,
       'failed_testcases': len(result.failures) + len(result.errors),
       'skipped_testcases': len(result.skipped),
       'status': 'PASS' if result.wasSuccessful() and not result.skipped else 'FAIL',
       'test_log_sha256': hashlib.sha256((destination / 'test.log').read_bytes()).hexdigest()}
with (destination / 'summary.json').open('x') as stream:
    json.dump({'snapshot': label, 'targets': [row], 'source_sha256': files,
               'performance_claim': False}, stream, indent=2)
    stream.write('\n')
print(json.dumps(row))
raise SystemExit(0 if row['status'] == 'PASS' else 1)
