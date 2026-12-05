"""Preserve the user-requested pause checkpoint and verified status write-up."""
from copy import deepcopy
from datetime import datetime, timezone
import json
import subprocess
import record_runfiles_profile_checkpoint as status_io
import update_invocation_status as proof

before = proof.STATUS.read_bytes()
status = json.loads(before)
revision = subprocess.check_output(['git', '-C', str(proof.WORK / 'skywalker'), 'rev-parse', 'HEAD']).decode().strip()
proof.require(revision == status['latest_source_revision'] == '425086be9595ab9aa54cd3eeddc3487c2946e56a', 'Source changed')
for args in (['diff', '--quiet'], ['diff', '--cached', '--quiet']):
    subprocess.run(['git', '-C', str(proof.WORK / 'skywalker'), *args], check=True)
untracked = subprocess.check_output(['git', '-C', str(proof.WORK / 'skywalker'), 'ls-files', '--others', '--exclude-standard']).decode().splitlines()
proof.require(len(untracked) == 12 and all(p.startswith('scripts/skywalker/') for p in untracked), 'Untracked source changed')
writeup = proof.STATUS.parent / 'SkyWalker-writeup-2026-11-15.json'
document = proof.read_json(writeup)
cleanup = proof.WORK / 'results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/cache-cleanup-v1/receipt.json'
removed = proof.read_json(cleanup)
proof.require(removed['status'] == 'COMPLETE' and removed['free_bytes_change'] == 25021906944, 'Cleanup receipt differs')
entry = {'status': 'PAUSED_AT_USER_REQUEST', 'recorded_at_utc': datetime.now(timezone.utc).isoformat(),
    'source_revision': revision, 'tracked_source_clean': True, 'preserved_untracked_files': untracked,
    'writeup': document['url'], 'writeup_receipt': proof.link(writeup), 'writeup_receipt_sha256': proof.digest(writeup),
    'validation_server': 'Stopped successfully by wrap_validation_20261115.sh after all jobs finished.',
    'latest_cleanup': proof.link(cleanup), 'latest_cleanup_receipt_sha256': proof.digest(cleanup),
    'qualification': 'M0_M3_INCOMPLETE',
    'resume_priority': 'Integrate bounded provider/configured-target/action-definition persistence for a complete real Go closure; then finish the registered correctness, ownership, memory and cost matrices.'}
updated = deepcopy(status)
updated['work_session_state'] = entry
updated['latest_evidence']['status_writeup'] = document['url']
status_io.write_status(before, updated)
print(json.dumps({'status': entry['status'], 'revision': revision, 'writeup': document['url'],
                  'qualification': entry['qualification']}))
