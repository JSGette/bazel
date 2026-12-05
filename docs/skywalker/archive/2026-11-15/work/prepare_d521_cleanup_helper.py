from pathlib import Path

work = Path(__file__).resolve().parent
text = (work / 'cleanup_wide_c2dd_coverage_gap_v1.py').read_text()
text = text.replace('six stopped wide retry paging caches', 'six stopped wide scalar-census caches')
text = text.replace('import record_wide_runfiles_paging_v2 as replay', 'import record_wide_configured_target_census_v1 as replay')
text = text.replace("NAME = 'c2dd9018-runfiles-paging-v1'", "NAME = 'd5210ada-provider-census-v1'")
text = text.replace('wide_runfiles_paging_attempts', 'wide_configured_target_census_attempts')
text = text.replace("entry['status'] == 'WIDE_RUNFILES_PAGING_CAPABILITY_FAILED'", "entry['status'] == 'EXACT_OUTPUTS_AND_COMPLETE_CONFIGURED_TARGET_CENSUS_PASS'")
text = text.replace("entry['replayed_error'] == 'ValueError: Fresh-command distinct first-restoration coverage differs'", "entry['replayed_error'] is None and entry['exact_three_upstream_output_bytes']")
text = text.replace('Recorded retry coverage failure differs', 'Recorded complete scalar-census evidence differs')
text = text.replace("'recorded_failure': entry", "'recorded_cohort': entry")
text = text.replace('Only six stopped retry state directories', 'Only six stopped scalar-census state directories')
destination = work / 'cleanup_wide_d521_census_v1.py'
with destination.open('x') as output:
    output.write(text)
