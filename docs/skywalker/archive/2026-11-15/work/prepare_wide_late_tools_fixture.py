"""Create a read-only derived workspace with one late native runfiles consumer."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import sys

WORK = Path('/mnt/c/Users/jgett/Documents/Codex/2026-11-13/rea/work')
sys.path.insert(0, str(WORK / 'skywalker/scripts/skywalker'))
import benchmark
import workload_commands

SOURCE = Path('/mnt/skywalker-20261113/workloads/datadog-wide-three')
INVENTORY = SOURCE.with_suffix('.inventory.json')
BASE_DIGEST = '5008eceb1d088a27cd7716c2df0867e7faeb6d1404cdcecba55e40683f32a233'
DEST = SOURCE.parent / 'datadog-wide-late-tools-v1'
EVIDENCE = WORK / 'results/skywalker-m3-wide-late-tools/fixture-v1'
EXEC_TOOLS = [
    '@@+http_archive+gcrypt//:gost-s-box',
    '@@rules_cc_autoconf+//autoconf/private/module_parser:module_parser',
    '@@rules_cc_autoconf+//autoconf/private/linkopts_gen:linkopts_gen',
    '@@+http_archive+gpg-error//:gen-posix-lock-obj',
    '@@+http_archive+gpg-error//:mkheader',
    '@@rules_cc_autoconf+//autoconf/macros/AC_C_RESTRICT:restrict_resolver',
    '@@rules_cc_autoconf+//autoconf/macros/AC_C_INLINE:inline_resolver',
    '//tasks/schema:produce_byproduct',
    '@@rules_cc_autoconf+//gnulib/private/conditional_hdrs:conditional_hdrs',
    '//tasks/schema:codegen_settings_main',
    '@@rules_cc_autoconf+//autoconf/private/checker:checker_bin',
    '//tasks/schema:merge_schema',
    '@@rules_cc_autoconf+//autoconf/private/src_gen:src_gen',
    '@@rules_cc_autoconf+//autoconf/private/resolver:resolver_bin',
    '@@bison+//:src/bison',
    '@@gawk+//:gawk',
    '@@+http_archive+gpg-error//:mkerrcodes',
    '@@rules_go+//proto:go_grpc_v2_reset_plugin_',
    '@@gazelle++go_deps+com_github_grpc_ecosystem_grpc_gateway_v2//:go_apiv2_reset_plugin_',
    '@@rules_go+//proto:go_proto_reset_plugin_',
]
TARGET_TOOLS = ['//cmd/cluster-agent:cluster-agent', '//cmd/process-agent:process-agent',
                '//cmd/trace-agent:trace-agent']
BZL = '''# Native runfiles demand for a registered diagnostic workload.
def _late_tools(ctx):
    tools = [target[DefaultInfo].files_to_run for target in ctx.attr.exec_tools + ctx.attr.target_tools]
    if len(tools) != 23:
        fail("Expected exactly 23 native tools")
    for tool in tools:
        if tool.executable == None:
            fail("Registered native tool has no executable")
    output = ctx.actions.declare_file("verified.txt")
    ctx.actions.run_shell(
        outputs = [output],
        tools = tools,
        arguments = [output.path],
        command = "printf 'skywalker-late-tools-v1:23\\\\n' > \\\"$1\\\"",
        mnemonic = "SkyWalkerLateRunfiles",
    )
    return [DefaultInfo(files = depset([output]))]

late_tools = rule(implementation = _late_tools, attrs = {
    "exec_tools": attr.label_list(cfg = "exec", allow_files = False),
    "target_tools": attr.label_list(allow_files = False),
})
'''


def main():
    if os.name != 'posix' or os.geteuid() == 0:
        raise ValueError('Run as the ordinary Linux workspace owner')
    workload_commands.verify_snapshot({'snapshot': str(SOURCE), 'readonly': True,
        'inventory': str(INVENTORY), 'inventory_sha256': BASE_DIGEST})
    if DEST.exists() or EVIDENCE.exists() or DEST.parent.resolve(strict=True) != DEST.parent:
        raise ValueError('Fresh canonical derived workspace and evidence paths required')
    evidence = WORK / 'results/skywalker-m3-wide-three/37efb74c-page-coverage-v1/page-coverage-observations.json'
    observed = json.loads(evidence.read_text())
    if observed['published_pages'] != 23 or len(observed['physical_records']) != 23:
        raise ValueError('Missing physical native page observations')
    EVIDENCE.mkdir(parents=True)
    shutil.copytree(SOURCE, DEST, symlinks=True)
    if benchmark.snapshot(SOURCE) != benchmark.snapshot(DEST):
        raise ValueError('Base clone differs')
    DEST.chmod(0o755)
    package = DEST / 'skywalker_late_tools'
    package.mkdir()
    additions = {
        'skywalker_late_tools/defs.bzl': BZL,
        'skywalker_late_tools/BUILD.bazel':
            'load(":defs.bzl", "late_tools")\nlate_tools(\n    name = "verify",\n'
            + '    exec_tools = ' + json.dumps(EXEC_TOOLS, indent=8) + ',\n'
            + '    target_tools = ' + json.dumps(TARGET_TOOLS, indent=8) + ',\n)\n',
    }
    for name, content in additions.items():
        with (DEST / name).open('x') as output:
            output.write(content)
        (DEST / name).chmod(0o444)
    package.chmod(0o555)
    DEST.chmod(0o555)
    base, derived = benchmark.snapshot(SOURCE), benchmark.snapshot(DEST)
    expected_extra = set(additions) | {'skywalker_late_tools'}
    if set(derived) - set(base) != expected_extra or any(derived[k] != v for k, v in base.items()):
        raise ValueError('Derived source differs outside declared additive fixture')
    inventory = {}
    for name, row in derived.items():
        entry = {'kind': row['kind'], 'mode_before_readonly': row['mode']}
        if row['kind'] == 'file':
            entry.update(bytes=row['size'], sha256=row['sha256'])
        elif row['kind'] == 'symlink':
            entry['target'] = row['target']
        inventory[name] = entry
    path = EVIDENCE / 'source-inventory.json'
    benchmark.dump(path, inventory)
    pin = {'snapshot': str(DEST), 'readonly': True, 'inventory': str(path),
           'inventory_sha256': benchmark.sha(path)}
    workload_commands.verify_snapshot(pin)
    result = {'status': 'DERIVED_READ_ONLY_FIXTURE_PREPARED_NOT_EXECUTED', 'source': pin,
        'base_source': str(SOURCE), 'base_inventory_sha256': BASE_DIGEST,
        'base_revision': 'c20cfc1c158a71fab3be6e53515d1a18cfb0b220',
        'base_git_tree': 'f8c826f2939c3e235da64e94dc374c7a2d856f33',
        'derived_workspace_has_original_git_tree': False,
        'additions': {k: benchmark.sha(DEST / k) for k in additions},
        'exec_tools': EXEC_TOOLS, 'target_tools': TARGET_TOOLS,
        'target_order': TARGET_TOOLS + ['//skywalker_late_tools:verify'],
        'expected_extra_output': 'skywalker-late-tools-v1:23\n',
        'required_diagnostic_flag': '--nocheck_visibility',
        'visibility_scope': 'Some observed build tools are private. The diagnostic explicitly disables visibility checks; this is not a general Bazel-compatibility claim.',
        'observation_sha256': benchmark.sha(evidence), 'helper_sha256': benchmark.sha(__file__),
        'purpose': 'Demand all 23 native tool runfiles through a late real action after the three primary target windows.',
        'qualification': 'M3_HOLD', 'performance_claim': False}
    benchmark.dump(EVIDENCE / 'fixture.json', result)
    print(json.dumps({'status': result['status'], 'source': pin, 'added_files': len(additions)}))


if __name__ == '__main__':
    main()
