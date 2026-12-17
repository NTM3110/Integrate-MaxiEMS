from pathlib import Path
import subprocess
import tempfile
import unittest


DEPLOY = (Path(__file__).resolve().parents[2] / 'remote/usr/local/libexec/maxiems-deploy-ops').read_text()


def operation(name, opening='{', closing='}'):
    marker = f'{name}() {opening}'
    end = f'\n{closing}'
    return marker + DEPLOY.split(marker, 1)[1].split(end, 1)[0] + end


class ModbusConfigMigrationTest(unittest.TestCase):
    def operations(self, commands, transaction, config):
        functions = ['die() { printf "%s\\n" "$1" >&2; exit 65; }']
        for name in ('check_modbus_config_parents', 'snapshot_modbus_server_configs',
                     'restore_modbus_server_configs', 'require_modbus_server_migrated'):
            functions.append(operation(name))
        return subprocess.run(['bash', '-euc', '\n'.join(functions) + '\n' + commands,
                               'bash', str(transaction), str(config)], capture_output=True, text=True)

    def routed_setup(self, root, needed, *, stop_works=True):
        case_arm = next(line for line in DEPLOY.splitlines() if line.lstrip().startswith('bms-setup)'))
        dispatch_guard = DEPLOY.split('\n' + case_arm, 1)[0].rsplit('\nif ', 1)[1].split('\ncase ', 1)[0]
        shell = '''
root="$3"
probe="$4"
stop_works="$5"
MAXIEMS_DEPLOY_LOCK="$root/lock"
MAXIEMS_DEPLOY_STATE="$root"
MANAGED_CONFIG="$root/config"
trace="$root/trace"
die() { printf '%s\\n' "$1" >&2; exit 65; }
require_root_owned() { test "$1" = "$root"; }
validate_release_id() { test "$1" = transaction; }
active_transaction_is() { test "$1" = transaction; }
transaction_dir() { printf '%s\\n' "$root/$1"; }
systemctl() {
    case "$1" in
        stop) printf '%s\\n' stop >> "$trace" ;;
        is-active) test "$stop_works" = false ;;
        *) return 1 ;;
    esac
}
bms_setup() {
    printf '%s\\n' "$*" >> "$trace"
    if [[ "$1" == modbus-server-repair-needed ]]; then
        printf '%s\\n' "$probe"
    fi
    if [[ "$1" == repair-modbus-server ]]; then
        test -f "$root"/modbus-backup.*/ModbusTcp.config
    fi
}
'''
        shell += '\n'.join((
            operation('check_modbus_config_parents'),
            operation('archive_modbus_server_snapshot', opening='(', closing=')'),
            operation('repair_modbus_server_for_transaction'),
            'if ' + dispatch_guard,
            'case "$1" in\n' + case_arm + '\nesac',
        ))
        shell = shell.replace('/usr/bin/systemctl', 'systemctl').replace(
            '/usr/local/libexec/maxiems-bms-setup', 'bms_setup')
        return subprocess.run(['bash', '-euc', shell, 'bash', 'bms-setup', 'real', str(root), needed,
                               str(stop_works).lower()], capture_output=True, text=True)

    def test_setup_snapshots_modbus_config_before_repair_and_stops_edge(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'lock').mkdir()
            (root / 'lock/id').write_text('transaction\n')
            transaction = root / 'transaction'
            transaction.mkdir()
            config = root / 'config'
            base = config / 'Controller/Bms'
            base.mkdir(parents=True)
            legacy = base / 'ModbusTcp.config'
            legacy.write_text('original legacy data\n')
            result = self.operations('snapshot_modbus_server_configs "$1" "$2"', transaction, config)
            self.assertEqual(result.returncode, 0, result.stderr)

            result = self.routed_setup(root, 'yes')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual((root / 'trace').read_text().splitlines(),
                             ['modbus-server-repair-needed', 'stop', 'repair-modbus-server', 'setup real'])
            backup, = root.glob('modbus-backup.*')
            self.assertEqual((backup / legacy.name).read_text(), legacy.read_text())
            self.assertEqual(backup.stat().st_mode & 0o777, 0o700)

            # Replacing the per-release transaction on a retry does not erase the durable backup.
            (transaction / 'bms-modbus-server-configs' / legacy.name).unlink()
            self.assertTrue((backup / legacy.name).is_file())

    def test_setup_preserves_healthy_config_and_refuses_repair_while_edge_is_active(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'lock').mkdir()
            (root / 'lock/id').write_text('transaction\n')
            (root / 'transaction/bms-modbus-server-configs').mkdir(parents=True)

            result = self.routed_setup(root, 'no')
            self.assertEqual(result.returncode, 0, result.stderr)
            trace = root / 'trace'
            self.assertEqual(trace.read_text().splitlines(), ['modbus-server-repair-needed', 'setup real'])
            trace.unlink()

            result = self.routed_setup(root, 'yes', stop_works=False)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Edge is still active', result.stderr)
            self.assertEqual(trace.read_text().splitlines(), ['modbus-server-repair-needed', 'stop'])

    def test_rollback_restores_legacy_and_current_entries_only(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            transaction = root / 'transaction'
            transaction.mkdir()
            config = root / 'config'
            base = config / 'Controller/Bms'
            old = base / 'ModbusTcp/legacy.config'
            old.parent.mkdir(parents=True)
            old.write_text('old settings\n')
            direct = base / 'ModbusTcp.config'
            direct.write_text('direct legacy settings\n')
            current = base / 'ModbusServer%007eexisting.config'
            current.write_text('existing settings\n')
            unrelated = base / 'Iec104Server.config'
            unrelated.write_text('IEC 104 before\n')

            result = self.operations('snapshot_modbus_server_configs "$1" "$2"', transaction, config)
            self.assertEqual(result.returncode, 0, result.stderr)
            old.unlink()
            direct.unlink()
            current.write_text('updated settings\n')
            created = base / 'ModbusServer%007emigrated.config'
            created.write_text('migrated settings\n')
            unrelated.write_text('IEC 104 after\n')

            result = self.operations('restore_modbus_server_configs "$1" "$2"', transaction, config)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(old.read_text(), 'old settings\n')
            self.assertEqual(direct.read_text(), 'direct legacy settings\n')
            self.assertEqual(current.read_text(), 'existing settings\n')
            self.assertEqual(unrelated.read_text(), 'IEC 104 after\n')
            self.assertFalse(created.exists())

    def test_rollback_rejects_a_symlinked_configuration_parent(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            transaction = root / 'transaction'
            (transaction / 'bms-modbus-server-configs').mkdir(parents=True)
            config = root / 'config'
            config.mkdir()
            external = root / 'external'
            foreign = external / 'Bms/ModbusServer%007eother.config'
            foreign.parent.mkdir(parents=True)
            foreign.write_text('external settings\n')
            (config / 'Controller').symlink_to(external)

            result = self.operations('restore_modbus_server_configs "$1" "$2"', transaction, config)
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(foreign.read_text(), 'external settings\n')

    def test_rollback_recreates_missing_directories(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            transaction = root / 'transaction'
            transaction.mkdir()
            config = root / 'config'
            base = config / 'Controller/Bms'
            base.mkdir(parents=True)
            legacy = base / 'ModbusTcp%007esaved.config'
            legacy.write_text('legacy settings\n')

            result = self.operations('snapshot_modbus_server_configs "$1" "$2"', transaction, config)
            self.assertEqual(result.returncode, 0, result.stderr)
            legacy.unlink()
            base.rmdir()
            base.parent.rmdir()

            result = self.operations('restore_modbus_server_configs "$1" "$2"', transaction, config)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(legacy.read_text(), 'legacy settings\n')

    def test_rollback_rejects_a_symlink_above_config(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            transaction = root / 'transaction'
            (transaction / 'bms-modbus-server-configs').mkdir(parents=True)
            external = root / 'external'
            foreign = external / 'config/Controller/Bms/ModbusServer%007eother.config'
            foreign.parent.mkdir(parents=True)
            foreign.write_text('external settings\n')
            shared = root / 'shared'
            shared.symlink_to(external)

            result = self.operations('restore_modbus_server_configs "$1" "$2"', transaction, shared / 'config')
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(foreign.read_text(), 'external settings\n')

    def test_deployment_gate_rejects_pending_legacy_configs(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            config = root / 'config'
            base = config / 'Controller/Bms'
            (base / 'ModbusTcp').mkdir(parents=True)
            (base / 'ModbusServer%007emigrated.config').write_text('migrated settings\n')
            check = 'require_modbus_server_migrated "$2"'
            self.assertEqual(self.operations(check, root, config).returncode, 0)
            for legacy in (base / 'ModbusTcp/legacy.config', base / 'ModbusTcp%007esaved.config'):
                with self.subTest(legacy=legacy.name):
                    legacy.write_text('legacy settings\n')
                    result = self.operations(check, root, config)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn('migration incomplete', result.stderr)
                    legacy.unlink()
