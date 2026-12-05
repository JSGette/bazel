"""Reuse the immutable validation-binary capture protocol for checkpoint 164."""
from pathlib import Path

source = Path(__file__).with_name('capture_validation_binary160.py').read_text()
for old, new in [
    ('paging160', 'paging164'),
    ('f862b1ba782f48a734f89d849104ee4006335ae5', '289f7ffe74ddf8405e0b9ca051f939341660e9c8'),
    ('skywalker-f862b1ba-linux-x86_64', 'skywalker-289f7ffe-linux-x86_64'),
]:
    assert old in source
    source = source.replace(old, new)
exec(compile(source, str(__file__) + ':capture', 'exec'))
