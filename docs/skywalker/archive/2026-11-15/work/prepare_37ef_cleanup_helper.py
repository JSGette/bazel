"""Specialize the existing guarded scalar-census cleanup for the sealed page-coverage run."""
from pathlib import Path
import hashlib

work = Path(__file__).resolve().parent
source = work / 'cleanup_wide_d521_census_v1.py'
assert hashlib.sha256(source.read_bytes()).hexdigest() == '50e165261e4992c373904b1f09d3fa226f513554f0c939fd1faa940da9cb97e3'
text = source.read_text().replace("NAME = 'd5210ada-provider-census-v1'", "NAME = '37efb74c-page-coverage-v1'")
assert text != source.read_text()
target = work / 'cleanup_wide_37ef_coverage_v1.py'
with target.open('x', newline='\n') as stream:
    stream.write(text)
print(hashlib.sha256(target.read_bytes()).hexdigest())
