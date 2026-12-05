"""Read-only bounded live-row preservation for diagnosis, not a performance-qualified run."""
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import struct
import time

NAME = '37efb74c-page-coverage-v1'
WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
ROOT = Path('/home/jgett/skywalker-m3-wide-20261114') / NAME / 'candidate_action_paging_zero'
DEST = WORK / 'results/skywalker-m3-wide-three' / NAME / 'live-rich-pages'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def chunk(data, children=()):
    return sha(b'SkyWalkerChunkV1' + struct.pack('>ii', len(data), len(children))
               + b''.join(bytes.fromhex(c) for c in children) + data)


def main():
    DEST.mkdir()
    database_path = ROOT / 'base/skywalker/action-values.sqlite'
    records = {}
    attempts = 0
    deadline = time.monotonic() + 1800
    while time.monotonic() < deadline:
        attempts += 1
        with sqlite3.connect(database_path.as_uri() + '?mode=ro', uri=True, timeout=2) as db:
            db.execute('PRAGMA query_only=ON')
            db.execute('BEGIN')
            # Scalar lengths are checked before selecting any BLOB. This reader never writes to
            # the application DB and keeps at most one bounded native payload in Python at a time.
            rows = db.execute("SELECT semantic_key,snapshot,codec,value,certificate,length(v.data),length(b.data) "
                "FROM completed c JOIN chunks v ON c.value=v.digest JOIN chunks b ON c.certificate=b.digest "
                "WHERE codec LIKE 'action-runfiles-owned-v2:%' LIMIT 33").fetchall()
            if len(rows) > 32:
                raise ValueError('Fixed wide page cap exceeded')
            for semantic, snapshot, codec, value, certificate, size, binding_size in rows:
                if not re.fullmatch(r'action-page:[1-9][0-9]*', semantic) or not 0 < size <= 4 << 20 or not 0 < binding_size <= 16384:
                    raise ValueError('Invalid bounded native page row')
                if semantic in records:
                    if records[semantic]['value_digest'] != value:
                        raise ValueError('Publication changed unexpectedly')
                    continue
                if len(records) >= 32:
                    raise ValueError('Preservation exceeds fixed page cap')
                data = db.execute('SELECT data FROM chunks WHERE digest=?', (value,)).fetchone()[0]
                binding = db.execute('SELECT data FROM chunks WHERE digest=?', (certificate,)).fetchone()[0]
                children = db.execute('SELECT child FROM edges WHERE parent=? ORDER BY child', (certificate,)).fetchall()
                if children != [(value,)] or chunk(data) != value or chunk(binding, [value]) != certificate:
                    raise ValueError('Physical chunk framing or binding edge differs')
                if db.execute('SELECT 1 FROM edges WHERE parent=? LIMIT 1', (value,)).fetchone() is not None:
                    raise ValueError('Native payload must be a leaf chunk')
                raw = sha(data)
                stem = semantic.replace(':', '-')
                for name, body in [(stem + '.bin', data), (stem + '.binding', binding)]:
                    with (DEST / name).open('xb') as output:
                        output.write(body)
                records[semantic] = {
                    'semantic_key': semantic, 'snapshot': snapshot, 'codec': codec,
                    'value_digest': value, 'certificate_digest': certificate,
                    'raw_sha256': raw, 'bytes': size, 'payload': stem + '.bin',
                    'binding': stem + '.binding', 'binding_sha256': sha(binding),
                    'binding_text': binding.decode('utf-8'),
                    'printable_snippets': [s.decode('ascii') for s in
                        re.findall(rb'[\x20-\x7e]{8,512}', data[:4096])[:12]],
                }
                with (DEST / (stem + '.json')).open('x') as output:
                    json.dump(records[semantic], output, indent=2)
                    output.write('\n')
                print(json.dumps({'captured': semantic, 'bytes': size, 'count': len(records)}), flush=True)
            db.rollback()
        if len(records) == 23 or (ROOT / 'result.json').exists():
            break
        time.sleep(5)
    result = {'status': 'BOUNDED_READ_ONLY_LIVE_ROW_CAPTURE', 'pages': records,
              'attempts': attempts, 'database': str(database_path),
              'helper_sha256': sha(Path(__file__).read_bytes()),
              'scope': 'Concurrent diagnostic reader; no native decode, restoration or performance claim',
              'qualification': 'M3_HOLD'}
    with (DEST / 'capture.json').open('x') as output:
        json.dump(result, output, indent=2)
        output.write('\n')
    print(json.dumps({'captured_pages': len(records), 'attempts': attempts}))


if __name__ == '__main__':
    main()
