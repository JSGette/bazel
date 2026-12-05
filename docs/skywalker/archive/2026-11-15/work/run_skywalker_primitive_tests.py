import hashlib
import json
import os
from pathlib import Path
import subprocess
import urllib.request

runtime = Path('/mnt/skywalker-20261113/reference-tests')
runtime.mkdir(parents=True, exist_ok=True)
source = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker')
jdk = Path('/home/jgett/skycache-20261029/vanilla-build-output/external/rules_java++toolchains+remotejdk25_linux/bin')
coordinates = [
    ('org.xerial', 'sqlite-jdbc', '3.54.1.0'),
    ('com.google.guava', 'guava', '33.7.2-jre'),
    ('com.google.guava', 'failureaccess', '1.0.3'),
    ('com.google.code.findbugs', 'jsr305', '3.0.2'),
    ('junit', 'junit', '4.13.2'),
    ('org.hamcrest', 'hamcrest-core', '1.3'),
    ('com.google.truth', 'truth', '1.4.2'),
]
jars = []
manifest = []
for group, name, version in coordinates:
    jar = runtime / f'{name}-{version}.jar'
    url = f'https://repo1.maven.org/maven2/{group.replace(".", "/")}/{name}/{version}/{jar.name}'
    if not jar.exists():
        with urllib.request.urlopen(url, timeout=60) as response:
            jar.write_bytes(response.read())
    digest = hashlib.sha256(jar.read_bytes()).hexdigest()
    if name == 'sqlite-jdbc':
        assert digest == 'f8dce420a6016278497f4f0560f65602b9db858de141b541cf91a4644ebe4639'
    manifest.append({'url': url, 'sha256': digest})
    jars.append(str(jar))
(runtime / 'dependency-manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
classes = runtime / 'classes'
classes.mkdir(exist_ok=True)
classpath = ':'.join(jars)
temporary = runtime / 'jvm-tmp'
temporary.mkdir(exist_ok=True)
native_dir = runtime / 'native'
assert hashlib.sha256((native_dir / 'libsqlitejdbc.so').read_bytes()).hexdigest() == '9149f234a03da04caba72ce534dfa0f0e5b999ae8d03d630034be65f24c7b44c'
env = dict(os.environ, TMPDIR=str(temporary), TMP=str(temporary), TEMP=str(temporary))
files = [source / f'src/main/java/com/google/devtools/build/lib/skywalker/{name}.java'
         for name in ['ByteBudget', 'SqliteCompletionStore']]
files += [source / f'src/test/java/com/google/devtools/build/lib/skywalker/{name}.java'
          for name in ['ByteBudgetTest', 'SqliteCompletionStoreTest', 'SqliteCompletionStoreCampaign']]
subprocess.run([str(jdk / 'javac'), '-J-XX:-UsePerfData', '-J-Djava.io.tmpdir=' + str(temporary), '-proc:none', '-cp', classpath, '-d', str(classes), *map(str, files)], check=True, env=env)
result = subprocess.run([str(jdk / 'java'), '-XX:-UsePerfData', '-Djava.io.tmpdir=' + str(temporary),
    '-Dorg.sqlite.lib.path=' + str(native_dir), '--enable-native-access=ALL-UNNAMED', '-cp', f'{classes}:{classpath}',
    'org.junit.runner.JUnitCore',
    'com.google.devtools.build.lib.skywalker.ByteBudgetTest',
    'com.google.devtools.build.lib.skywalker.SqliteCompletionStoreTest'], text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=env)
(runtime / 'test-result.txt').write_text(result.stdout)
print(result.stdout)
raise SystemExit(result.returncode)
