"""Xác minh policy sudo thực sự do install.sh sinh cho probe local."""
import fnmatch
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class LocalProbeSudoPolicyTest(unittest.TestCase):
    def test_generated_sudoers_has_exact_probe_verb_without_arbitrary_shell(self):
        source = (ROOT / 'release/install.sh').read_text()
        start = source.index('\t{\n\t\tprintf \'Defaults:')
        end = source.index('} > "$temporary_root/sudoers"', start)
        render = source[start:end] + '} > "$temporary_root/sudoers"'
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run(['bash', '-c', 'set -eu\ntemporary_user=mxlocal-fixture\ntemporary_root=$1\n' + render,
                            'fixture', directory], check=True, capture_output=True)
            path = Path(directory) / 'sudoers'
            # Real sudo tools validate syntax and parse the emitted policy, rather than a second hand-written fixture.
            subprocess.run([shutil.which('visudo') or '/usr/sbin/visudo', '-cf', str(path)], check=True, capture_output=True)
            parsed = subprocess.run(['cvtsudoers', '-i', 'sudoers', '-f', 'json', str(path)],
                                    check=True, text=True, capture_output=True)
            policy = json.loads(parsed.stdout)
            spec = policy['User_Specs'][0]
            self.assertEqual([dict(username='mxlocal-fixture')], spec['User_List'])
            commands = spec['Cmnd_Specs'][0]['Commands']
            rules = [item['command'] for item in commands]
            helper = '/usr/local/libexec/maxiems-local-bootstrap-helper'
            self.assertEqual(['/usr/bin/true', helper + ' inspect-installed',
                              helper + ' install-layout /tmp/maxiems-bootstrap-' + '?' * 32], rules)
            self.assertIn(helper + ' inspect-installed', rules)
            for denied in ('/bin/sh -c id', '/bin/bash -c id', '/usr/bin/id',
                           helper + ' inspect-installed extra', helper + ' arbitrary-operation',
                           helper + ' install-layout /etc'):
                self.assertFalse(any(fnmatch.fnmatchcase(denied, rule) for rule in rules), denied)

    def test_inspect_verb_is_read_only_and_does_not_accept_extra_arguments(self):
        helper = (ROOT / 'remote/usr/local/libexec/maxiems-bootstrap-helper').read_text()
        helper = helper.replace('[[ "$(/usr/bin/id -u)" == \'0\' ]] || exit 64', ': # fixture bypasses root identity only')
        with tempfile.TemporaryDirectory() as directory:
            helper = helper.replace('/var/lib/maxiems', directory + '/maxiems').replace('/etc/maxiems', directory + '/legacy')
            file = Path(directory) / 'helper'
            file.write_text(helper)
            result = subprocess.run(['bash', str(file), 'inspect-installed'], text=True, capture_output=True)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertFalse(json.loads(result.stdout)['configurationExists'])
            rejected = subprocess.run(['bash', str(file), 'inspect-installed', 'extra'], capture_output=True)
            self.assertEqual(64, rejected.returncode)
            self.assertEqual([file], list(Path(directory).iterdir()))
