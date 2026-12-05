#!/usr/bin/env bash
set -euo pipefail
work=/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work
bundle=$work/results/skywalker-m3-wide-three/d5210ada-provider-census-v1/frozen
python3 -B -m unittest discover -s "$bundle" -p 'test_*census_v1.py'
python3 -B - <<'PY'
from pathlib import Path
import sys
folder = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/results/skywalker-m3-wide-three/d5210ada-provider-census-v1/frozen')
sys.path.insert(0, str(folder))
import capture_wide_configured_target_census_v1 as capture
prep = capture.prep
registration = prep.read(folder / 'registration.json')
manifest = prep.read(folder / (prep.ARM + '-prepared.json'))
capture.validate_mode(registration, prep.read(folder / 'protocol-registration.json'), manifest,
                      prep.read(folder / 'provenance/v5-prepared.json'))
capture.validate_provenance(folder, registration, manifest)
print('Frozen configured-target census mode and native prerequisites verified', flush=True)
PY
state=/home/jgett/skywalker-validation-20261114
"$work/toolchains/bazel-9.3.2-linux-x86_64" --output_user_root="$state/user-root" \
  --output_base="$state/output-base" --server_javabase=/mnt/skywalker-20261113/jdk25 \
  --host_jvm_args=-Xmx1536m --host_jvm_args="-Djava.io.tmpdir=$state/tmp" shutdown
exec python3 -B "$bundle/run_verified_wide_configured_target_census_v1.py" \
  candidate_action_paging_zero --bundle "$bundle" \
  --bundle-sha256 66646ce4c27629b663c5d48ed8321dd89023e31513bdfff69b8c50358bcc69d3
