from pathlib import Path
import json
import shutil

root = Path(__file__).resolve().parent.parent
out = root / 'outputs'
path = out / 'SkyWalker-status.json'
status = json.loads(path.read_text())
assert status['revision'] == '2ff10938d46187dcf2d20748272236ad604ac81f'
proof = json.loads((root / 'work/results/skywalker-m3-normalizer/native-results-2ff10938/summary.json').read_text())
assert proof['status'] == 'CAPABILITY_PROBE_PASS'
saved = out / 'skywalker-history/SkyWalker-status-2ff10938-before-normalizer.json'
assert not saved.exists()
shutil.copyfile(path, saved)
milestone = status['milestones']['M3']
milestone['passed'] += ['Pinned Datadog normalizer builds and passes exact JSON behavior on upstream and candidate; executable and normalized output bytes match.']
milestone['missing'] = [item.replace('Datadog normalizer and wider multi-binary closure (normalizer capability runs in progress)',
                                    'Wider Datadog multi-binary closure and complete declared behavior corpus')
                        for item in milestone['missing']]
status['latest_evidence']['datadog_normalizer'] = '../work/results/skywalker-m3-normalizer/native-results-2ff10938/summary.json'
status['validation_totals']['actual_datadog_normalizer_capability_invocations'] = 2
path.write_text(json.dumps(status, indent=2) + '\n')
print('Recorded verified Datadog normalizer capability; M3 remains HOLD')
