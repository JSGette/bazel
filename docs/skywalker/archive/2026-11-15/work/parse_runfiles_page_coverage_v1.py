"""Parse bounded scalar page identities without hydrating any native value."""
import re

PREFIX = 'SkyWalker finite runfiles page coverage: '
MARKER = PREFIX[:-2]
MAX_PAGES = 32
MAX_LINE = 1 << 20
MAX_RECORD = 16384
LONG_MAX = (1 << 63) - 1
UINT = r'(?:0|[1-9][0-9]{0,18})'
UUID = r'[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}'
DIGEST = r'[0-9a-f]{64}'
PAGE = re.compile(
    r'PageCoverage\[pageId=(?P<page_id>' + UINT + r'), owner=(?:'
    r'ActionPublicationOwner\[runtimeEpoch=(?P<action_epoch>' + UUID + r'), '
    r'generation=(?P<generation>' + UINT + r'), nativeKey=Digest\[hex=(?P<native_key>' + DIGEST + r')\]\]'
    r'|GraphPublicationOwner\[graph=GraphOwner\[runtimeEpoch=(?P<graph_epoch>' + UUID + r'), '
    r'nodeIncarnation=(?P<incarnation>' + UINT + r'), valueGeneration=(?P<value_generation>' + UINT + r')\]\])'
    r', candidate=Digest\[hex=(?P<candidate>' + DIGEST + r')\], encodedBytes=(?P<encoded_bytes>' + UINT + r'), '
    r'firstRestored=(?P<restored>true|false)\]')


def require(condition, message):
    if not condition:
        raise ValueError(message)


def parse_record(text):
    require(len(text) <= MAX_RECORD and text.startswith('[') and text.endswith(']'),
            'Invalid bounded coverage record')
    rows, offset = [], 1
    while offset < len(text) - 1:
        require(len(rows) < MAX_PAGES, 'Page coverage exceeds fixed profile cap')
        match = PAGE.match(text, offset)
        require(match is not None, 'Malformed page coverage schema')
        row = match.groupdict()
        for field in ('page_id', 'generation', 'incarnation', 'value_generation', 'encoded_bytes'):
            if row[field] is not None:
                row[field] = int(row[field])
                require(0 < row[field] <= LONG_MAX, 'Coverage counter outside positive long range')
        require(row['encoded_bytes'] <= 4 << 20, 'Coverage payload exceeds wide record cap')
        row['restored'] = row['restored'] == 'true'
        require(not rows or rows[-1]['page_id'] < row['page_id'], 'Page IDs must be unique and sorted')
        rows.append(row)
        offset = match.end()
        if offset < len(text) - 1:
            require(text.startswith(', ', offset), 'Malformed coverage separator')
            offset += 2
            require(offset < len(text) - 1, 'Trailing coverage separator')
    require(offset == len(text) - 1, 'Trailing coverage data')
    return rows


def parse_console(stream):
    records = []
    while True:
        line = stream.readline(MAX_LINE + 1)
        if not line:
            break
        require(len(line) <= MAX_LINE, 'Oversized log line')
        if MARKER not in line:
            continue
        require(line.count(MARKER) == 1 and PREFIX in line, 'Malformed coverage marker')
        before, text = line.split(PREFIX, 1)
        require(before in ('', 'INFO: '), 'Unexpected coverage event prefix')
        records.append(parse_record(text.rstrip('\r\n')))
        require(len(records) == 1, 'Duplicate coverage event')
    require(len(records) == 1, 'Missing coverage event')
    return records[0]


def wide_observation(rows, admission):
    require(len(rows) == admission['current']['pages'] == admission['committedPublications'] == 23,
            'Wide coverage must identify all 23 unretired publications')
    require(all(row['action_epoch'] is not None for row in rows), 'Expected action publication owners')
    require(len({r['action_epoch'] for r in rows}) == 1, 'Mixed runtime epochs')
    require(len({r['generation'] for r in rows}) == len(rows), 'Duplicate native owner generation')
    require(len({r['native_key'] for r in rows}) == len(rows), 'Duplicate native key binding')
    restored = sum(row['restored'] for row in rows)
    require(restored == admission['firstRestoredPages'], 'Coverage and first-restored counter disagree')
    return {'pages': rows, 'published_pages': len(rows), 'first_restored_pages': restored,
            'unrestored_pages': [row for row in rows if not row['restored']],
            'cold_restore_coverage_complete': restored == 23,
            'provider_persistence_claim': False, 'qualification': 'M3_HOLD'}
