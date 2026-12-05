"""Run the frozen v4 protocol unit tests and retain exact source/JUnit evidence."""
from pathlib import Path
import hashlib
import json
import re
import sys
import time
import unittest
import xml.etree.ElementTree as ET

work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
mirror = Path('/mnt/skywalker-20261113/candidate-source')
snapshot, = sys.argv[1:]
assert re.fullmatch('paging[0-9]+', snapshot)
manifest = json.loads((work / 'build-snapshots' / snapshot / 'candidate-snapshot.json').read_text())
for rel, expected in manifest['files'].items():
    assert hashlib.sha256((mirror / rel).read_bytes()).hexdigest() == expected, rel
label = snapshot + '-python'
target = 'scripts/skywalker/NativeInstrumentationV4ProtocolTests'
destination = work / 'results/skywalker-paging' / label
destination.mkdir(exist_ok=False)
case_dir = destination / target
case_dir.mkdir(parents=True)
source = mirror / 'scripts/skywalker'
sys.path.insert(0, str(source))
sys.dont_write_bytecode = True
suite_xml = ET.Element('testsuite', name='native_v4_protocol_unit_tests')
nodes = {}

class EvidenceResult(unittest.TextTestResult):
    def startTest(self, test):
        super().startTest(test)
        classname, _, name = test.id().rpartition('.')
        nodes[test.id()] = ET.SubElement(suite_xml, 'testcase', classname=classname, name=name)
    def addFailure(self, test, error):
        super().addFailure(test, error)
        ET.SubElement(nodes[test.id()], 'failure').text = self._exc_info_to_string(error, test)
    def addError(self, test, error):
        super().addError(test, error)
        ET.SubElement(nodes[test.id()], 'error').text = self._exc_info_to_string(error, test)
    def addSkip(self, test, reason):
        super().addSkip(test, reason)
        ET.SubElement(nodes[test.id()], 'skipped', message=reason)
    def addSubTest(self, test, subtest, error):
        super().addSubTest(test, subtest, error)
        if error is not None:
            ET.SubElement(nodes[test.id()], 'failure', message=str(subtest)).text = self._exc_info_to_string(error, subtest)
    def addUnexpectedSuccess(self, test):
        super().addUnexpectedSuccess(test)
        ET.SubElement(nodes[test.id()], 'failure', message='unexpected success')

suite = unittest.defaultTestLoader.loadTestsFromNames([
    'test_native_timing_v4', 'test_native_instrumentation_v4'])
started = time.monotonic()
with (case_dir / 'test.log').open('x') as stream:
    result = unittest.TextTestRunner(stream=stream, verbosity=2, resultclass=EvidenceResult).run(suite)
elapsed = time.monotonic() - started
failed = sum(bool(list(node.iter('failure')) or list(node.iter('error'))) for node in nodes.values())
skipped = sum(bool(list(node.iter('skipped'))) for node in nodes.values())
assert result.testsRun == len(nodes)
suite_xml.set('tests', str(result.testsRun))
suite_xml.set('failures', str(failed))
suite_xml.set('skipped', str(skipped))
suite_xml.set('time', str(elapsed))
ET.ElementTree(suite_xml).write(case_dir / 'test.xml', encoding='utf-8', xml_declaration=True)
source_hashes = {}
for module in list(sys.modules.values()):
    filename = getattr(module, '__file__', None)
    if filename and Path(filename).resolve().is_relative_to(source):
        path = Path(filename).resolve()
        source_hashes[str(path.relative_to(mirror))] = hashlib.sha256(path.read_bytes()).hexdigest()
(case_dir / 'sources.json').write_text(json.dumps({
    'source_snapshot': snapshot, 'runner_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
    'python': sys.version, 'sources': source_hashes,
    'scope': 'Pure protocol/fault unit tests; synthetic timings do not qualify native performance.',
}, indent=2) + '\n')
files = {path.name: hashlib.sha256(path.read_bytes()).hexdigest() for path in case_dir.iterdir()}
row = {'target': target, 'files': files, 'testcases': result.testsRun,
       'failed_testcases': failed, 'failure_elements': len(list(suite_xml.iter('failure'))) + len(list(suite_xml.iter('error'))),
       'status': 'PASS' if result.wasSuccessful() else 'FAIL'}
summary = {'snapshot': label, 'source_snapshot': snapshot, 'evidence_kind': 'python_unittest', 'targets': [row]}
(destination / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
print(json.dumps(summary))
sys.exit(0 if result.wasSuccessful() else 1)
