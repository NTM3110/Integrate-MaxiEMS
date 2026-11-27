"""Safe provisioning contracts: never connects to PostgreSQL or changes host services."""
import importlib.machinery
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import hashlib
import re

ROOT = Path(__file__).resolve().parents[2]
loader = importlib.machinery.SourceFileLoader('bms_setup', str(ROOT / 'remote/usr/local/libexec/maxiems-bms-setup'))
spec = importlib.util.spec_from_loader(loader.name, loader)
module = importlib.util.module_from_spec(spec)
loader.exec_module(module)


class SetupTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        module.CONFIG = Path(self.temp.name) / 'config'
        module.CONFIG.mkdir()
        module.STATE = Path(self.temp.name) / 'state'
        self.statements = []
        self.password = b'admin'
        self.role = False
        self.database = False
        self.schema = False
        self.legacy_schema = False
        self.schema_version = None
        self.patches = [patch.object(module, 'sql', self.sql), patch.object(module.os, 'chown'),
                        patch.object(module.pwd, 'getpwnam'),
                        patch.object(module, 'SCHEMA', ROOT.parent / 'bms-schema')]
        for p in self.patches:
            p.start()
            self.addCleanup(p.stop)

    def sql(self, query, database='postgres'):
        self.statements.append(query)
        if 'pg_roles' in query:
            return '1' if self.role else ''
        if 'pg_database' in query and 'pg_get_userbyid' not in query:
            return '1' if self.database else ''
        if 'pg_get_userbyid' in query:
            return 'maxiems_bms'
        if query.startswith('CREATE ROLE'):
            self.role = True
        if query.startswith('CREATE DATABASE'):
            self.database = True
        if query.startswith("SELECT to_regnamespace"):
            return 't' if self.schema else 'f'
        if query.startswith("SELECT to_regclass('bms.schema_version')"):
            return 't' if self.legacy_schema else 'f'
        if query.startswith("SELECT to_regclass('bms.site')"):
            return 't' if self.schema and not self.legacy_schema else 'f'
        if query.startswith('SELECT installed_schema_version'):
            return str(self.schema_version) if self.schema_version else ''
        if query.startswith('BEGIN;\nSET LOCAL ROLE maxiems_bms;'):
            self.schema, self.schema_version = True, 15
            return ''
        if 'schema_version' in query:
            return '8'
        if 'JOIN bms.auth_user_role' in query or query.startswith('SELECT count(*) FROM bms.account'):
            return '1'
        if 'encode(password_hash' in query:
            salt = b'0123456789abcdef'
            return hashlib.pbkdf2_hmac('sha256', self.password, salt, 600000).hex() + ':' + salt.hex()
        return ''

    def seed_exact_old_demo(self):
        fixture = ROOT / 'tests/helpers/fixtures/20261020040824-6509d8be90a6/maxiems-bms-setup.py'
        legacy_loader = importlib.machinery.SourceFileLoader('legacy_bms_setup', str(fixture))
        legacy_spec = importlib.util.spec_from_loader(legacy_loader.name, legacy_loader)
        legacy = importlib.util.module_from_spec(legacy_spec)
        legacy_loader.exec_module(legacy)
        legacy.CONFIG, legacy.STATE = module.CONFIG, module.STATE
        with patch.object(legacy, 'sql', self.sql):
            legacy.setup('demo')

    def config_snapshot(self):
        return {str(p.relative_to(module.CONFIG)): p.read_bytes() for p in module.CONFIG.rglob('*.config')}

    def test_exact_old_demo_release_migrates_and_repeats_without_reset(self):
        self.seed_exact_old_demo()
        credentials = (module.STATE / 'database.json').read_bytes()
        custom = module.config_path('Bridge.BmsModbus.Serial.maxiems-modbus1')
        custom.write_text(custom.read_text().replace('/dev/ttyBMS3', '/dev/ttyUSB2')
                          .replace('baudRate=I"9600"', 'baudRate=I"19200"'))
        self.statements.clear()
        module.migrate_demo_to_real()
        self.assertEqual('real\n', (module.STATE / module.PROFILE_MARKER).read_text())
        for index, port in enumerate(['/dev/ttyS1', '/dev/ttyUSB2', '/dev/ttyS9']):
            text = module.config_path(f'Bridge.BmsModbus.Serial.maxiems-modbus{index}').read_text()
            self.assertIn(f'portName="{port}"', text)
            self.assertIn(f'id="modbus{index}"', text)
        self.assertIn('baudRate=I"19200"', module.config_path('Bridge.BmsModbus.Serial.maxiems-modbus1').read_text())
        self.assertEqual(credentials, (module.STATE / 'database.json').read_bytes())
        self.assertFalse(any(q.startswith('CREATE') for q in self.statements))
        before = self.config_snapshot()
        module.migrate_demo_to_real()
        self.assertEqual(before, self.config_snapshot())
        with self.assertRaisesRegex(RuntimeError, 'differs'):
            module.setup('demo')

    def test_no_flag_old_demo_upgrade_is_rejected(self):
        self.seed_exact_old_demo()
        before = self.config_snapshot()
        with self.assertRaisesRegex(RuntimeError, 'differs'):
            module.setup('real')
        self.assertEqual(before, self.config_snapshot())

    def test_invalid_last_bridge_fails_before_any_mutation_or_sql(self):
        self.seed_exact_old_demo()
        bad = module.config_path('Bridge.BmsModbus.Serial.maxiems-modbus2')
        bad.write_text(bad.read_text().replace('/dev/ttyBMS5', '/dev/ttyBMS1'))
        before = self.config_snapshot()
        self.statements.clear()
        with self.assertRaisesRegex(RuntimeError, 'unsupported or mismatched'):
            module.migrate_demo_to_real()
        self.assertEqual(before, self.config_snapshot())
        self.assertEqual([], self.statements)
        self.assertEqual('demo\n', (module.STATE / module.PROFILE_MARKER).read_text())

    def test_legacy_factory_demo_migrates_with_profile(self):
        self.seed_exact_old_demo()
        for index in range(3):
            new = module.config_path(f'Bridge.BmsModbus.Serial.maxiems-modbus{index}')
            old = module.config_path(f'Bridge.Modbus.Serial.maxiems-modbus{index}')
            old.parent.mkdir(parents=True, exist_ok=True)
            old.write_text(new.read_text().replace('Bridge.BmsModbus.Serial', 'Bridge.Modbus.Serial'))
            new.unlink()
        module.migrate_demo_to_real()
        self.assertFalse(module.config_path('Bridge.Modbus.Serial.maxiems-modbus0').exists())
        self.assertIn('portName="/dev/ttyS1"', module.config_path('Bridge.BmsModbus.Serial.maxiems-modbus0').read_text())

    def test_custom_port_collision_is_rejected_before_mutation_or_sql(self):
        self.seed_exact_old_demo()
        bridge = module.config_path('Bridge.BmsModbus.Serial.maxiems-modbus1')
        bridge.write_text(bridge.read_text().replace('/dev/ttyBMS3', '/dev/ttyS1'))
        before = self.config_snapshot()
        self.statements.clear()
        with self.assertRaisesRegex(RuntimeError, 'one physical port'):
            module.migrate_demo_to_real()
        self.assertEqual(before, self.config_snapshot())
        self.assertEqual([], self.statements)
        self.assertEqual('demo\n', (module.STATE / module.PROFILE_MARKER).read_text())

    def test_partial_failure_restores_old_factory_ports_and_profile(self):
        self.seed_exact_old_demo()
        before = self.config_snapshot()
        original = module.atomic_replace
        calls = 0
        def fail_once(path, content, metadata):
            nonlocal calls
            calls += 1
            if calls == 2:
                raise OSError('injected write failure')
            return original(path, content, metadata)
        with patch.object(module, 'atomic_replace', side_effect=fail_once):
            with self.assertRaisesRegex(OSError, 'injected'):
                module.migrate_demo_to_real()
        self.assertEqual(before, self.config_snapshot())
        self.assertEqual('demo\n', (module.STATE / module.PROFILE_MARKER).read_text())

    def test_active_in_process_demo_is_rejected(self):
        self.seed_exact_old_demo()
        simulator = module.CONFIG / 'simulator.config'
        simulator.write_text('service.factoryPid="Bms.Huasu.Demo"\nenabled=B"true"\n')
        with self.assertRaisesRegex(RuntimeError, 'in-process'):
            module.migrate_demo_to_real()
        simulator.write_text('service.pid="io.openems.edge.bms.huasu.demo.BmsHuasuDemoImpl"\n')
        with self.assertRaisesRegex(RuntimeError, 'in-process'):
            module.migrate_demo_to_real()

    def test_fresh_real_setup_generates_db_secret_and_three_serial_bridges(self):
        module.setup('real')
        files = list(module.CONFIG.rglob('*.config'))
        self.assertEqual(11, len(files))
        bridges = [module.config_path(f'Bridge.BmsModbus.Serial.maxiems-modbus{i}').read_text() for i in range(3)]
        self.assertIn('portName="/dev/ttyS1"', bridges[0])
        self.assertIn('portName="/dev/ttyS7"', bridges[1])
        self.assertIn('portName="/dev/ttyS9"', bridges[2])
        self.assertTrue(all('responseTimeoutMs=I"100"' in bridge for bridge in bridges))
        self.assertTrue(all('batchLogMode="SUMMARY_AND_FAILURES"' in bridge for bridge in bridges))
        self.assertIn('bootstrapAdminPassword="admin"', module.config_path(module.AUTH_PID).read_text())
        self.assertEqual(0o600, (module.STATE / 'database.json').stat().st_mode & 0o777)
        self.assertIn('r3Schema=B"true"', module.config_path(module.DB_PID).read_text())
        migration = next(q for q in self.statements if q.startswith('BEGIN;'))
        self.assertEqual(1, len(re.findall(r'^BEGIN;$', migration, re.M)))
        self.assertEqual(1, len(re.findall(r'^COMMIT;$', migration, re.M)))
        self.assertIn('CREATE TABLE bms.account', migration)
        self.assertIn('trigger_reference_sample_id', migration)
        module.ready()
        self.assertTrue((module.STATE / 'ready').exists())

    def test_update_preserves_configs_secrets_and_changed_admin(self):
        module.setup('real')
        module.ready()
        db = module.config_path(module.DB_PID)
        db.write_text('existing custom connection')
        before = (module.STATE / 'database.json').read_bytes()
        self.statements.clear()
        self.password = b'changed-password'
        module.setup('real')
        module.ready()
        self.assertEqual('existing custom connection\nr3Schema=B"true"\n', db.read_text())
        self.assertEqual(before, (module.STATE / 'database.json').read_bytes())
        self.assertFalse(any(q.startswith('CREATE') for q in self.statements))

    def test_r3_upgrade_preserves_credentials_and_enables_only_r3_setting(self):
        module.setup('real')
        db = module.config_path(module.DB_PID)
        original = db.read_text().replace('r3Schema=B"true"', 'r3Schema=B"false"')
        db.write_text(original)
        credential = (module.STATE / 'database.json').read_bytes()
        self.schema_version = 11
        self.statements.clear()
        module.setup('real')
        self.assertEqual(15, self.schema_version)
        self.assertEqual(original.replace('r3Schema=B"false"', 'r3Schema=B"true"'), db.read_text())
        self.assertEqual(credential, (module.STATE / 'database.json').read_bytes())
        self.assertFalse(any(q.startswith('CREATE ROLE') or q.startswith('CREATE DATABASE') for q in self.statements))

    def test_failed_r3_upgrade_does_not_publish_config_or_profile(self):
        self.schema, self.schema_version = True, 11
        def fail_migration(query, database='postgres'):
            if query.startswith('BEGIN;'):
                raise RuntimeError('migration rejected')
            return self.sql(query, database)
        with patch.object(module, 'sql', side_effect=fail_migration):
            with self.assertRaisesRegex(RuntimeError, 'migration rejected'):
                module.setup('real')
        self.assertFalse(module.config_path(module.DB_PID).exists())
        self.assertFalse((module.STATE / module.PROFILE_MARKER).exists())
        self.assertEqual(11, self.schema_version)

    def test_legacy_schema_requires_explicit_migration_without_config_change(self):
        self.schema = self.legacy_schema = True
        with self.assertRaisesRegex(RuntimeError, 'Legacy BMS database requires an explicit data migration'):
            module.setup('real')
        self.assertFalse(module.config_path(module.DB_PID).exists())
        self.assertFalse(any(q.startswith('BEGIN;') for q in self.statements))

    def test_future_schema_is_rejected_before_migration(self):
        self.schema, self.schema_version = True, 16
        with self.assertRaisesRegex(RuntimeError, 'version is unsupported'):
            module.setup('real')
        self.assertFalse(any(q.startswith('BEGIN;') for q in self.statements))

    def test_missing_migration_is_rejected_before_schema_queries(self):
        with patch.object(module, 'SCHEMA', Path(self.temp.name) / 'missing'):
            with self.assertRaisesRegex(RuntimeError, 'complete R3 migration sequence'):
                module.provision_r3_schema()
        self.assertEqual([], self.statements)

    def test_ready_rejects_incomplete_r3_version(self):
        module.setup('real')
        self.schema_version = 11
        with patch.object(module.time, 'monotonic', side_effect=[0, 1, 181]), patch.object(module.time, 'sleep'):
            with self.assertRaisesRegex(RuntimeError, 'did not become ready'):
                module.ready()
        self.assertFalse((module.STATE / 'ready').exists())

    def test_unmanaged_database_is_never_adopted_or_reset(self):
        self.database = True
        with self.assertRaisesRegex(RuntimeError, 'unmanaged'):
            module.setup('real')
        self.assertFalse((module.STATE / 'database.json').exists())
        self.assertFalse(any(q.startswith('CREATE') for q in self.statements))

    def test_unknown_profile_is_rejected_before_state_creation(self):
        with self.assertRaisesRegex(RuntimeError, 'must be real or demo'):
            module.setup('staging')
        self.assertFalse(module.STATE.exists())

    def test_missing_schema_never_reports_ready(self):
        module.setup('real')
        with patch.object(module.time, 'monotonic', side_effect=[0, 181]):
            with self.assertRaisesRegex(RuntimeError, 'did not become ready'):
                module.ready()
        self.assertFalse((module.STATE / 'ready').exists())

    def test_demo_uses_same_ids_with_demo_pty_paths_and_profile_is_locked(self):
        module.setup('demo')
        for index, port in enumerate(['/dev/ttyBMS1', '/dev/ttyBMS3', '/dev/ttyBMS5']):
            text = module.config_path(f'Bridge.BmsModbus.Serial.maxiems-modbus{index}').read_text()
            self.assertIn(f'id="modbus{index}"', text)
            self.assertIn(f'portName="{port}"', text)
        with self.assertRaisesRegex(RuntimeError, 'differs'):
            module.setup('real')

    def test_update_migrates_managed_bridge_without_losing_serial_settings(self):
        module.setup('real')
        new = module.config_path('Bridge.BmsModbus.Serial.maxiems-modbus0')
        old = module.config_path('Bridge.Modbus.Serial.maxiems-modbus0')
        old.parent.mkdir(parents=True, exist_ok=True)
        legacy = new.read_text().replace('Bridge.BmsModbus.Serial', 'Bridge.Modbus.Serial')
        legacy = legacy.replace('baudRate=I"9600"', 'baudRate=I"19200"')
        legacy = legacy.replace('responseTimeoutMs=I"100"\n', '')
        old.write_text(legacy)
        new.unlink()

        module.setup('real')

        migrated = new.read_text()
        self.assertFalse(old.exists())
        self.assertIn('id="modbus0"', migrated)
        self.assertIn('portName="/dev/ttyS1"', migrated)
        self.assertIn('baudRate=I"19200"', migrated)
        self.assertIn('responseTimeoutMs=I"100"', migrated)
        self.assertIn('batchLogMode="SUMMARY_AND_FAILURES"', migrated)
        module.setup('real')
        self.assertEqual(migrated, new.read_text())

    def test_migration_rejects_duplicate_factory_configs_for_one_port(self):
        module.setup('real')
        new = module.config_path('Bridge.BmsModbus.Serial.maxiems-modbus0')
        old = module.config_path('Bridge.Modbus.Serial.maxiems-modbus0')
        old.parent.mkdir(parents=True, exist_ok=True)
        original = new.read_text()
        old.write_text(original.replace('Bridge.BmsModbus.Serial', 'Bridge.Modbus.Serial'))

        with self.assertRaisesRegex(RuntimeError, 'Duplicate managed serial bridge modbus0'):
            module.setup('real')

        self.assertEqual(original, new.read_text())
        self.assertTrue(old.exists())

    def test_legacy_managed_install_without_bridges_seeds_selected_profile(self):
        module.STATE.mkdir()
        (module.STATE / 'database.json').write_text('{"password":"' + ('a' * 64) + '"}')
        self.role = True
        self.database = True

        module.setup('demo')

        for index, port in enumerate(['/dev/ttyBMS1', '/dev/ttyBMS3', '/dev/ttyBMS5']):
            text = module.config_path(f'Bridge.BmsModbus.Serial.maxiems-modbus{index}').read_text()
            self.assertIn(f'portName="{port}"', text)
        self.assertEqual('demo\n', (module.STATE / module.PROFILE_MARKER).read_text())

    def test_legacy_managed_install_with_any_bridge_requires_explicit_migration(self):
        module.STATE.mkdir()
        (module.STATE / 'database.json').write_text('{"password":"' + ('a' * 64) + '"}')
        self.role = True
        self.database = True
        existing = module.config_path('Bridge.Modbus.Serial.maxiems-modbus0')
        existing.parent.mkdir(parents=True)
        existing.write_text('portName="/dev/custom"\n')

        with self.assertRaisesRegex(RuntimeError, 'explicit migration'):
            module.setup('demo')

        self.assertEqual('portName="/dev/custom"\n', existing.read_text())
        self.assertFalse((module.STATE / module.PROFILE_MARKER).exists())
        self.assertFalse(module.config_path('Bridge.Modbus.Serial.maxiems-modbus1').exists())

    def test_legacy_managed_install_preserves_all_existing_bridges_without_marker(self):
        module.STATE.mkdir()
        (module.STATE / 'database.json').write_text('{"password":"' + ('a' * 64) + '"}')
        self.role = True
        self.database = True
        before = {}
        for index in range(3):
            path = module.config_path(f'Bridge.Modbus.Serial.maxiems-modbus{index}')
            path.parent.mkdir(parents=True, exist_ok=True)
            content = f'id="custom{index}"\nportName="/dev/custom{index}"\n'
            path.write_text(content)
            before[path] = content

        with self.assertRaisesRegex(RuntimeError, 'explicit migration'):
            module.setup('real')

        for path, content in before.items():
            self.assertEqual(content, path.read_text())
        self.assertFalse((module.STATE / module.PROFILE_MARKER).exists())


if __name__ == '__main__':
    unittest.main()
