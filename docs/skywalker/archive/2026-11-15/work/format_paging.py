from pathlib import Path
import subprocess

repo = Path(__file__).resolve().parent / 'skywalker'
def git(*args):
    return subprocess.check_output(['git', '-C', str(repo), *args]).decode().splitlines()
names = set(git('diff', '--name-only', 'HEAD') + git('ls-files', '--others', '--exclude-standard'))
base = '/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work/skywalker/'
java = [base + name for name in sorted(names) if name.endswith('.java')]
build = [base + name for name in sorted(names) if Path(name).name == 'BUILD']
if java:
    subprocess.run(['wsl', '-d', 'Ubuntu', '-u', 'jgett', '--',
                    '/mnt/skywalker-20261113/jdk25/bin/java', '-jar',
                    '/home/jgett/bazel-multiworktree-20261031/local-tools/google-java-format-1.30.0.jar',
                    '--replace', *java], check=True)
if build:
    subprocess.run(['wsl', '-d', 'Ubuntu', '-u', 'jgett', '--',
                    '/home/jgett/bazel-multiworktree-20261031/local-tools/buildifier-8.2.1',
                    *build], check=True)
print(f'Formatted {len(java)} Java and {len(build)} BUILD files')
