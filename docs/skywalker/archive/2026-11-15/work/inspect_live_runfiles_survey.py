"""Read current complete survey lines; this is progress only, never final validation."""
import json
from pathlib import Path
import sys
from parse_runfiles_shape_survey_v3 import PREFIX, unique, validate_record

rows = []
for line in Path(sys.argv[1]).read_text().splitlines():
    if PREFIX not in line:
        continue
    row = json.loads(line.split(PREFIX, 1)[1], object_pairs_hook=unique)
    if row['type'] == 'record':
        validate_record(row)
        rows.append(row)
fields = ('files_total', 'unique_objects', 'examined_edges', 'maximum_depth',
          'maximum_array_width', 'maximum_mapping_entries', 'maximum_path_characters',
          'maximum_path_segments', 'path_characters_examined')
print(json.dumps({'scope': 'INCOMPLETE_LIVE_PROGRESS_ONLY', 'records': len(rows),
    'maxima': {key: max((row[key] for row in rows), default=0) for key in fields},
    'truncations': [{key: row[key] for key in ('sequence', 'target', 'stop', 'opaque_boundaries')}
                    for row in rows if row['truncated']],
    'classes': sorted({bucket['name'] for row in rows for bucket in row['classes']}),
    'qualification': 'M3_HOLD'}))
