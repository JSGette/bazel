"""Preserve and stop only the identified task-owned recorder, never a native build."""
import datetime
import hashlib
import json
import os
from pathlib import Path
import select
import signal
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
EVIDENCE = WORK / 'results/skywalker-m3-normalizer-edits/d7265b43-v1'
STATUS = WORK.parent / 'outputs/SkyWalker-status.json'
PID = 2768501
KEY = 'normalizer_source_shared_edits'
OLD_SHA = '7d975e8e7496d30bddb216adecd1bc39760e1bd6bf8d73e0ebb3baf8a78b1020'
NEW_SHA = 'aaec7d1a1b46870a10a0356094294fb1f859fe3e75046ef0ec7af5ecebb206ea'


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def entry():
    return json.loads(STATUS.read_bytes())['post_checkpoint_prototypes'].get(KEY)


def main():
    assert __debug__ and sys.platform == 'linux' and os.getuid() == 1000
    if entry() is not None:
        print(json.dumps({'status': 'ALREADY_RECORDED', 'process_signalled': False}))
        return
    old = (WORK / 'record_normalizer_edits.py').read_bytes()
    new = (WORK / 'record_normalizer_edits_v2.py').read_bytes()
    assert digest(old) == OLD_SHA and digest(new) == NEW_SHA
    descriptor = os.pidfd_open(PID)
    try:
        proc = Path('/proc') / str(PID)
        assert proc.stat().st_uid == os.getuid()
        argv = proc.joinpath('cmdline').read_bytes().rstrip(b'\0').decode().split('\0')
        assert Path(argv[0]).name == 'python3'
        assert argv[1:] == ['-B', str(WORK / 'record_normalizer_edits.py'), 'd7265b43-v1',
                            '--matrix-sha256', 'f1a06fec2ecfa571b1e17faf574938a9dc2607360f6bec808eeb349fb49b6d93']
        start_ticks = int(proc.joinpath('stat').read_text().split()[21])
        elapsed = float(Path('/proc/uptime').read_text().split()[0]) - start_ticks / os.sysconf('SC_CLK_TCK')
        assert elapsed > 30 * 60 and entry() is None
        dest = EVIDENCE / 'recorder-recovery-v2'
        dest.mkdir(exist_ok=False)
        with (dest / 'original-recorder.py').open('xb') as stream:
            stream.write(old)
        before = {
            'status': 'IDENTIFIED_RECORDER_REPLACEMENT', 'pid': PID, 'process_start_ticks': start_ticks,
            'argv': argv, 'elapsed_seconds_observed': elapsed,
            'observed_utc': datetime.datetime.now(datetime.timezone.utc).isoformat(),
            'original_recorder_sha256': OLD_SHA, 'replacement_recorder_sha256': NEW_SHA,
            'status_before_sha256': digest(STATUS.read_bytes()),
            'reason': 'Unopened captured inventory keys caused redundant per-component filesystem resolution across DrvFS. Version 2 validates those dictionary keys lexically; opened evidence paths and all raw proof checks remain.',
            'native_invocations_repeated': False,
        }
        with (dest / 'identified-process.json').open('x') as stream:
            json.dump(before, stream, indent=2)
            stream.write('\n')
        signal.pidfd_send_signal(descriptor, signal.SIGTERM)
        poller = select.poll()
        poller.register(descriptor, select.POLLIN)
        assert poller.poll(10000), 'Recorder did not exit; retain exact process handle and inspect'
        after = {
            'status': 'RECORDER_INTERRUPTED_BEFORE_STATUS_WRITE' if entry() is None else 'RECORDER_FINISHED_DURING_REPLACEMENT',
            'process_signalled': True, 'pidfd_exit_observed': True,
            'native_invocations_repeated': False,
            'identified_process_sha256': digest((dest / 'identified-process.json').read_bytes()),
            'status_after_sha256': digest(STATUS.read_bytes()),
        }
        with (dest / 'interruption.json').open('x') as stream:
            json.dump(after, stream, indent=2)
            stream.write('\n')
        print(json.dumps(after))
    finally:
        os.close(descriptor)


if __name__ == '__main__':
    main()
