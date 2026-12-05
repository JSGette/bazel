from pathlib import Path
import datetime
import json

project = Path(__file__).resolve().parent.parent
record = {
    'status': 'CANCELLED_BEFORE_BUILD_USER_REQUESTED_CACHE_PURGE',
    'recorded_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
    'reason': 'User requested purging older Bazel outputs and caches, including repository cache.',
    'stage_at_cancellation': 'Repository baseline hashing in workload_cache.verify; no build started.',
    'build_outcome': 'NOT_RUN; cancellation is not a native build failure.',
    'candidate_outcome': 'NOT_RUN',
    'frozen_registration': 'frozen-harness-c0a5c4c4-v2',
    'registration_valid_for_resume': False,
    'resume_requirement': 'Create a new cache-state registration after purge; do not silently reuse v2.',
    'purge_repopulated_caches': False,
}
path = project / 'work/results/skywalker-m3-wide-three/upstream-v2-user-purge-cancellation.json'
with path.open('x') as stream:
    json.dump(record, stream, indent=2)
    stream.write('\n')
status_path = project / 'outputs/SkyWalker-status.json'
status = json.loads(status_path.read_text(encoding='utf-8-sig'))
status['post_checkpoint_prototypes']['wide_three'].update({
    'status': record['status'],
    'cancellation_record': '../work/results/skywalker-m3-wide-three/upstream-v2-user-purge-cancellation.json',
    'resume_requirement': record['resume_requirement'],
})
status['cache_purge'] = {'status': 'IN_PROGRESS', 'source_and_packaged_artifacts_preserved': True,
                       'benchmark_restart': 'Not scheduled; avoid refilling purged caches.'}
status_path.write_text(json.dumps(status, indent=2) + '\n', encoding='utf-8')
print(path)
