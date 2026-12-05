from copy import deepcopy
import unittest
import wide_late_tools_v1 as probe


class RegistrationTest(unittest.TestCase):
    def setUp(self):
        root = '/home/jgett/skywalker-m3-wide-20261114/base/' + probe.ARM
        self.original = {'argv': ['binary', '--output_base=' + root + '/base', 'build', '--jobs=4',
                                 '--', '//cmd/cluster-agent:cluster-agent', '//cmd/process-agent:process-agent',
                                 '//cmd/trace-agent:trace-agent'],
                         'shutdown_argv': ['binary', '--output_base=' + root + '/base', 'shutdown'],
                         'create_new_directories': [root + '/tmp'], 'source_revision': 'base', 'git_tree': 'base'}
        self.fixture = {'source': {'snapshot': '/derived', 'inventory': '/inventory', 'inventory_sha256': 'abc'},
                        'base_revision': 'base', 'base_git_tree': 'base'}
        self.registration = {'schema': 'wide-late-tools-v1', 'namespace': str(probe.NAMESPACE),
            'qualification': 'M3_HOLD', 'performance_claim': False, 'build_timeout_seconds': 3600,
            'minimum_free_bytes': 40 << 30, 'minimum_available_memory_bytes': 6 << 30,
            'command': probe.derived_command(self.original, self.fixture)}

    def test_only_declared_additions_and_derived_provenance(self):
        original = deepcopy(self.original)
        probe.validate_command(self.registration, self.original, self.fixture)
        self.assertEqual(self.original, original)
        command = self.registration['command']
        self.assertEqual(command['argv'][-1], probe.LATE)
        self.assertEqual(command['argv'][command['argv'].index('--') - 1], '--nocheck_visibility')
        self.assertIsNone(command['source_revision'])
        self.assertIsNone(command['git_tree'])

    def test_rejects_missing_flag_resource_change_reordering_and_forged_base(self):
        changes = []
        for field, value in [('qualification', 'M3_PASS'), ('minimum_free_bytes', 0),
                             ('build_timeout_seconds', 7200), ('performance_claim', True)]:
            changed = deepcopy(self.registration)
            changed[field] = value
            changes.append(changed)
        for operation in ('flag', 'order', 'base', 'environment', 'resource'):
            changed = deepcopy(self.registration)
            command = changed['command']
            if operation == 'flag':
                command['argv'].remove('--nocheck_visibility')
            elif operation == 'order':
                command['argv'][-1], command['argv'][-2] = command['argv'][-2], command['argv'][-1]
            elif operation == 'base':
                command['git_tree'] = 'base'
            elif operation == 'environment':
                command['environment'] = {'UNREGISTERED': '1'}
            else:
                command['argv'][3] = '--jobs=8'
            changes.append(changed)
        for changed in changes:
            with self.subTest(changed=changed), self.assertRaises(ValueError):
                probe.validate_command(changed, self.original, self.fixture)


if __name__ == '__main__':
    unittest.main()
