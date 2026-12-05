"""Read-only stopped SQLite diagnostic: bounded payload snippets, not native decoding."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sqlite3


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('database', type=Path)
    args = parser.parse_args()
    path = args.database.resolve(strict=True)
    with sqlite3.connect(path.as_uri() + '?mode=ro&immutable=1', uri=True) as database:
        database.execute('PRAGMA query_only=ON')
        count = 0
        for semantic, size, data in database.execute(
                "SELECT c.semantic_key, length(p.data), p.data FROM completed c JOIN chunks p "
                "ON c.value=p.digest WHERE length(p.data)<=4194304 AND substr(p.data,1,5)=x'5357524604' "
                "ORDER BY c.semantic_key LIMIT 33"):
            count += 1
            if count > 32:
                raise ValueError('More than fixed wide profile page cap')
            print(json.dumps({'semantic_key': semantic, 'bytes': size,
                              'raw_sha256': hashlib.sha256(data).hexdigest(),
                              'printable_snippets': [s.decode('ascii') for s in
                                  re.findall(rb'[\x20-\x7e]{8,512}', data[:4096])[:12]],
                              'native_decode': False}))
        print(json.dumps({'bounded_rich_records': count}))


if __name__ == '__main__':
    main()
