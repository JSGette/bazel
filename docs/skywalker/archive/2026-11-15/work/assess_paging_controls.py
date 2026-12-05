"""Extract restore counts without relabeling raw functional results as performance passes."""
from pathlib import Path
import json
import re
import sys

runtime = Path('/mnt/skywalker-20261113')
work = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
name = sys.argv[1] if len(sys.argv) > 1 else 'native-paging-cd920725'
root = runtime / 'evidence' / name
rows = []
for path in sorted(root.rglob('console.log')):
    snapshots = re.findall(r'Snapshot\[([^\n]+)\]', path.read_text(errors='replace'))
    for raw in snapshots:
        stats = {key: int(value) for key, value in re.findall(r'(\w+)=(\d+)', raw)}
        rows.append({'log': str(path.relative_to(root)), 'cumulative_snapshot': stats,
                     'restores_per_publication': stats['deserializations'] / max(1, stats['publications'])})
worst = max((row['restores_per_publication'] for row in rows), default=0)
functional = json.loads((root / 'summary.json').read_text())
expected = {'cold': 1, 'warm': 2, 'restart': 2, 'recursive-no-root': 1}
actual = {cohort: sum(Path(row['log']).parts[0] == cohort for row in rows) for cohort in expected}
complete = (actual == expected and len(rows) == sum(expected.values())
            and len(functional['cohorts']) == 4
            and all(row['status'] == 'FUNCTIONAL_PASS' for row in functional['cohorts'])
            and all(row['cumulative_snapshot']['encodedResidentTargetBytes'] == 0 for row in rows))
status = ('FAIL_INCOMPLETE_PROGRESS_EVIDENCE' if not complete else
          'FAIL_PROGRESS_CHURN' if worst > 32 else 'NO_PATHOLOGICAL_CHURN_OBSERVED')
report = {'run': name, 'raw_functional_summary': functional,
          'snapshots': rows, 'worst_cumulative_restores_per_publication': worst,
          'expected_snapshots_by_cohort': expected, 'actual_snapshots_by_cohort': actual,
          'max_cumulative_restores_per_publication': 32,
          'status': status,
          'scope': 'Descriptive cumulative progress guard, not qualified latency/memory economics',
          'performance_claim': False}
dest = work / 'results/skywalker-paging' / (name + '-restore-assessment.json')
with dest.open('x') as out:
    json.dump(report, out, indent=2)
    out.write('\n')
print(json.dumps({'status': report['status'], 'snapshots': len(rows), 'worst_restores_per_publication': worst, 'evidence': str(dest)}))
raise SystemExit(0 if status == 'NO_PATHOLOGICAL_CHURN_OBSERVED' else 1)
