import importlib.util
import importlib.machinery
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import subprocess


ROOT = Path(__file__).resolve().parents[2]
HELPER = ROOT / 'remote/usr/local/sbin/maxiems-journal-helper'


def load_helper():
    loader = importlib.machinery.SourceFileLoader('maxiems_journal_helper', str(HELPER))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class JournalHelperTests(unittest.TestCase):
    def test_status_accepts_only_canonical_managed_file(self):
        helper = load_helper()
        with tempfile.TemporaryDirectory() as directory:
            helper.CONFIG = Path(directory) / 'limits.conf'
            values = [128, 1024, 16, 8, 7, 30, 5000]
            helper.CONFIG.write_text(helper.canonical(values), encoding='utf-8')
            self.assertEqual(128, helper.read_status()['maximumUseMiB'])
            helper.CONFIG.write_text('[Journal]\nSystemMaxUse=128M\n', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'managed format'):
                helper.read_status()

    def test_configure_validates_range_writes_atomically_and_restarts_only_namespace(self):
        helper = load_helper()
        with tempfile.TemporaryDirectory() as directory:
            helper.CONFIG = Path(directory) / 'limits.conf'
            with mock.patch.object(helper.subprocess, 'run') as run:
                status = helper.configure(['128', '1024', '16', '8', '7', '30', '5000'])
            self.assertEqual(5000, status['rateLimitBurst'])
            run.assert_called_once()
            self.assertEqual(['/usr/bin/systemctl', 'restart',
                              'systemd-journald@maxiems-edge.service'], run.call_args.args[0])
            self.assertNotIn('maxiems-edge.service', run.call_args.args[0])
            with self.assertRaisesRegex(ValueError, 'maximumFileSizeMiB'):
                helper.validate(['32', '1024', '33', '8', '7', '30', '5000'])
            with self.assertRaisesRegex(ValueError, 'rateLimitBurst'):
                helper.validate(['128', '1024', '16', '8', '7', '30', '99'])

    def test_configure_refuses_unknown_existing_file(self):
        helper = load_helper()
        with tempfile.TemporaryDirectory() as directory:
            helper.CONFIG = Path(directory) / 'limits.conf'
            helper.CONFIG.write_text('[Journal]\nSystemMaxUse=128M\n', encoding='utf-8')
            with self.assertRaisesRegex(ValueError, 'managed format'):
                helper.configure(['128', '1024', '16', '8', '7', '30', '5000'])

    def test_failed_namespace_restart_restores_previous_limits(self):
        helper = load_helper()
        with tempfile.TemporaryDirectory() as directory:
            helper.CONFIG = Path(directory) / 'limits.conf'
            previous = helper.canonical([128, 1024, 16, 8, 7, 30, 5000])
            helper.CONFIG.write_text(previous, encoding='utf-8')
            failure = subprocess.CalledProcessError(1, ['/usr/bin/systemctl'])
            with mock.patch.object(helper.subprocess, 'run', side_effect=[failure, mock.DEFAULT]):
                with self.assertRaises(subprocess.CalledProcessError):
                    helper.configure(['256', '1024', '16', '8', '7', '30', '5000'])
            self.assertEqual(previous, helper.CONFIG.read_text(encoding='utf-8'))


if __name__ == '__main__':
    unittest.main()
