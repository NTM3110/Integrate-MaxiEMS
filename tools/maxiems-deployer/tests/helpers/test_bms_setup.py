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
            self.schema, self.schema_version = True, module.R3_VERSION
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

    def write_modbus_fixture(self, factory, suffix, *, named=False, enabled=True, **settings):
        separator = '~' if named else '.'
        pid = factory + separator + suffix
        path = module.config_path(pid.replace('~', '%007e'))
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(module.config_contents(pid, {
            'id': module.MODBUS_SERVER_ID, 'enabled': enabled, **settings,
        }, factory))
        return path

    def test_modbus_server_missing_is_created_disabled_and_probe_is_read_only(self):
        with patch('builtins.print') as output:
            module.repair_modbus_server(probe=True)
            output.assert_called_once_with('yes')
        self.assertEqual({}, self.config_snapshot())
        module.repair_modbus_server()
        [config] = module.modbus_server_files(module.MODBUS_SERVER)
        self.assertIn('enabled=B"false"', config.read_text())
        self.assertIn(f'service.pid="{module.MODBUS_SERVER}~{module.MODBUS_SERVER_ID}"', config.read_text())
        with patch('builtins.print') as output:
            module.repair_modbus_server(probe=True)
            output.assert_called_once_with('no')

    def test_modbus_server_preserves_usable_current_config_and_active_rtu_lease(self):
        current = self.write_modbus_fixture(module.MODBUS_SERVER, 'random', transport='SERIAL_RTU',
                                            serialPortId='modbus0', portName='/dev/ttyS1', unitId=9, dataAlarmMask=17)
        legacy = self.write_modbus_fixture(module.LEGACY_MODBUS_SERVER, 'old', named=True, unitId=11)
        bridge = module.config_path(f'{module.BMS_BRIDGE_FACTORY}.maxiems-modbus0')
        bridge.parent.mkdir(parents=True)
        bridge.write_text('id="modbus0"\nenabled=B"false"\n'
                          f'{module.MODBUS_RESERVATION}="{module.MODBUS_SERVER_ID}"\n'
                          f'{module.MODBUS_PREVIOUS_ENABLED}=B"true"\n')
        original, lease = current.read_bytes(), bridge.read_bytes()

        module.repair_modbus_server()
        self.assertFalse(legacy.exists())
        self.assertEqual(original, current.read_bytes())
        self.assertEqual(lease, bridge.read_bytes())

    def test_modbus_server_migrates_unique_named_legacy_config_and_preserves_values(self):
        legacy = self.write_modbus_fixture(module.LEGACY_MODBUS_SERVER, 'old', named=True, enabled=True,
                                          unitId=17, port=1503, dataAlarmMask=8, alias='Custom = label')
        module.repair_modbus_server()
        self.assertFalse(legacy.exists())
        [current] = module.modbus_server_files(module.MODBUS_SERVER)
        self.assertIn('enabled=B"true"', current.read_text())
        self.assertIn('unitId=I"17"', current.read_text())
        self.assertIn('port=I"1503"', current.read_text())
        self.assertIn('dataAlarmMask=I"8"', current.read_text())
        self.assertIn('alias="Custom \\= label"', current.read_text())

    def test_modbus_server_disables_ambiguous_legacy_instead_of_choosing_arbitrarily(self):
        old = self.write_modbus_fixture(module.LEGACY_MODBUS_SERVER, 'old', unitId=7)
        older = self.write_modbus_fixture(module.LEGACY_MODBUS_SERVER, 'older', named=True, unitId=8)
        module.repair_modbus_server()
        self.assertFalse(old.exists())
        self.assertFalse(older.exists())
        [current] = module.modbus_server_files(module.MODBUS_SERVER)
        self.assertIn('enabled=B"false"', current.read_text())
        self.assertNotIn('unitId=', current.read_text())

    def test_modbus_server_reset_conflict_releases_only_its_own_managed_rtu_lease(self):
        self.write_modbus_fixture(module.MODBUS_SERVER, 'one', unitId=7)
        self.write_modbus_fixture(module.MODBUS_SERVER, 'two', named=True, unitId=8)
        bridge = module.config_path(f'{module.BMS_BRIDGE_FACTORY}.maxiems-modbus0')
        bridge.parent.mkdir(parents=True)
        bridge.write_text('id="modbus0"\nenabled=B"false"\n'
                          f'{module.MODBUS_RESERVATION}="{module.MODBUS_SERVER_ID}"\n'
                          f'{module.MODBUS_PREVIOUS_ENABLED}=B"true"\n')
        other = bridge.parent / 'maxiems-modbus1.config'
        other.write_text(f'id="modbus1"\nenabled=B"false"\n{module.MODBUS_RESERVATION}="foreign"\n')
        expected = other.read_bytes()
        module.repair_modbus_server()
        [current] = module.modbus_server_files(module.MODBUS_SERVER)
        self.assertIn('enabled=B"false"', current.read_text())
        self.assertEqual('id="modbus0"\nenabled=B"true"\n', bridge.read_text())
        self.assertEqual(expected, other.read_bytes())
        self.assertEqual([], self.statements)

    def test_modbus_server_rejects_foreign_factory_without_mutating_config(self):
        legacy = self.write_modbus_fixture(module.LEGACY_MODBUS_SERVER, 'old')
        legacy.write_text(legacy.read_text().replace(
            f'service.factoryPid="{module.LEGACY_MODBUS_SERVER}"', 'service.factoryPid="Timedata.Rrd4j"'))
        before = self.config_snapshot()
        with self.assertRaisesRegex(RuntimeError, 'foreign factory'):
            module.repair_modbus_server()
        self.assertEqual(before, self.config_snapshot())

    def test_modbus_server_replaces_invalid_enabled_listener_with_disabled_defaults(self):
        for settings in ({'bindAddress': 'bad-host'},
                         {'transport': 'SERIAL_RTU', 'serialPortId': 'modbus1'},
                         {'transport': 'SERIAL_RTU', 'serialPortId': 'modbus1',
                          'portName': '/dev/ttyS7', 'parity': 'BAD'}):
            with self.subTest(settings=settings):
                current = self.write_modbus_fixture(module.MODBUS_SERVER, 'invalid', **settings)
                module.repair_modbus_server()
                self.assertFalse(current.exists())
                [configured] = module.modbus_server_files(module.MODBUS_SERVER)
                self.assertIn('enabled=B"false"', configured.read_text())
                configured.unlink()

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

    def test_real_to_demo_and_back_preserve_saved_hardware_ports_and_tuning(self):
        module.setup('real')
        bridges = [module.config_path(f'{module.BMS_BRIDGE_FACTORY}.maxiems-modbus{i}') for i in range(3)]
        bridges[0].write_text(bridges[0].read_text().replace('/dev/ttyS1', '/dev/ttyUSB4'))
        bridges[2].write_text(bridges[2].read_text().replace('/dev/ttyS9', '/dev/serial/by-id/custom-interface')
                              .replace('enabled=B"true"', 'enabled=B"false"'))
        state = module.STATE / module.REAL_BRIDGE_SETTINGS
        secret = (module.STATE / 'database.json').read_bytes()
        self.statements.clear()

        module.migrate_real_to_demo()

        self.assertEqual('demo\n', (module.STATE / module.PROFILE_MARKER).read_text())
        self.assertIn('portName="/dev/ttyBMS1"', bridges[0].read_text())
        self.assertIn('portName="/dev/ttyBMS3"', bridges[1].read_text())
        self.assertIn('portName=""', bridges[2].read_text())
        self.assertIn('enabled=B"false"', bridges[2].read_text())
        self.assertEqual(0o600, state.stat().st_mode & 0o777)
        before = (self.config_snapshot(), state.read_bytes())

        module.migrate_real_to_demo()

        self.assertEqual(before, (self.config_snapshot(), state.read_bytes()))
        bridges[0].write_text(bridges[0].read_text().replace('responseTimeoutMs=I"100"', 'responseTimeoutMs=I"40"'))
        module.migrate_demo_to_real()
        self.assertIn('portName="/dev/ttyUSB4"', bridges[0].read_text())
        self.assertIn('responseTimeoutMs=I"40"', bridges[0].read_text())
        self.assertIn('portName="/dev/serial/by-id/custom-interface"', bridges[2].read_text())
        self.assertIn('enabled=B"false"', bridges[2].read_text())
        self.assertEqual('real\n', (module.STATE / module.PROFILE_MARKER).read_text())
        self.assertEqual(secret, (module.STATE / 'database.json').read_bytes())
        self.assertFalse(state.exists())
        self.assertFalse(any(q.startswith('CREATE') for q in self.statements))

    def test_new_two_bridge_demo_migrates_back_to_three_real_bridges(self):
        module.setup('demo')
        third = module.config_path(f'{module.BMS_BRIDGE_FACTORY}.maxiems-modbus2')
        self.assertFalse(third.exists())

        module.migrate_demo_to_real()

        for index, port in enumerate(module.REAL_PORTS):
            bridge = module.config_path(f'{module.BMS_BRIDGE_FACTORY}.maxiems-modbus{index}')
            self.assertIn(f'portName="{port}"', bridge.read_text())
        self.assertIn('enabled=B"true"', third.read_text())

    def test_same_profile_demo_setup_deactivates_legacy_third_pty(self):
        self.seed_exact_old_demo()
        third = module.config_path(f'{module.BMS_BRIDGE_FACTORY}.maxiems-modbus2')

        module.setup('demo')

        self.assertIn('portName=""', third.read_text())
        self.assertIn('enabled=B"false"', third.read_text())
        module.migrate_demo_to_real()
        self.assertIn('portName="/dev/ttyS9"', third.read_text())
        self.assertIn('enabled=B"true"', third.read_text())

    def test_real_to_demo_rejects_serial_accessories_before_writes_or_sql(self):
        module.setup('real')
        candidate = module.CONFIG / 'serial-extra.config'
        fixtures = [
            ('service.factoryPid="Controller.Bms.ModbusTcp"\ntransport="SERIAL_RTU"\nenabled=B"true"\n', 'RTU server'),
            ('service.factoryPid="Controller.Bms.ModbusServer"\ntransport="SERIAL_RTU"\n', 'RTU server'),
            ('service.factoryPid="BMS.IoModule.Device"\nenabled=B"true"\n', 'I/O Module'),
            ('service.factoryPid="Bridge.Modbus.Serial"\nportName="/dev/ttyUSB0"\n', 'unmanaged serial'),
        ]
        for content, message in fixtures:
            with self.subTest(message=message, content=content):
                candidate.write_text(content)
                before = self.config_snapshot()
                self.statements.clear()
                with self.assertRaisesRegex(RuntimeError, message):
                    module.migrate_real_to_demo()
                self.assertEqual(before, self.config_snapshot())
                self.assertEqual([], self.statements)
        candidate.write_text('service.factoryPid="Controller.Bms.ModbusServer"\ntransport="TCP"\n'
                             'enabled=B"true"\nportName="/dev/ttyS9"\n')
        module.migrate_real_to_demo()
        self.assertIn('transport="TCP"', candidate.read_text())

    def test_real_to_demo_rolls_back_ports_marker_and_saved_settings_on_write_failure(self):
        module.setup('real')
        before = self.config_snapshot()
        original = module.atomic_replace
        failures = []

        def fail_once(path, content, metadata):
            if path.name == 'maxiems-modbus1.config' and not failures:
                failures.append(path)
                raise OSError('injected write failure')
            return original(path, content, metadata)

        with patch.object(module, 'atomic_replace', side_effect=fail_once):
            with self.assertRaisesRegex(OSError, 'injected'):
                module.migrate_real_to_demo()
        self.assertEqual(before, self.config_snapshot())
        self.assertEqual('real\n', (module.STATE / module.PROFILE_MARKER).read_text())
        self.assertFalse((module.STATE / module.REAL_BRIDGE_SETTINGS).exists())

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
        self.assertEqual(module.R3_VERSION, self.schema_version)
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

    def test_r3_account_deletion_upgrade_runs_only_pending_sql(self):
        self.schema, self.schema_version = True, 16
        module.provision_r3_schema()
        scripts = [sql for sql in self.statements if sql.startswith('BEGIN;')]
        self.assertEqual(1, len(scripts))
        self.assertIn('migration 017 requires schema version 16', scripts[0])
        self.assertNotIn('CREATE TABLE bms.account', scripts[0])
        self.assertNotIn('Expected R3 schema version 2', scripts[0])
        self.assertEqual(module.R3_VERSION, self.schema_version)
        self.statements.clear()
        module.provision_r3_schema()
        self.assertFalse(any(sql.startswith('BEGIN;') for sql in self.statements))

    def test_legacy_schema_requires_explicit_migration_without_config_change(self):
        self.schema = self.legacy_schema = True
        with self.assertRaisesRegex(RuntimeError, 'Legacy BMS database requires an explicit data migration'):
            module.setup('real')
        self.assertFalse(module.config_path(module.DB_PID).exists())
        self.assertFalse(any(q.startswith('BEGIN;') for q in self.statements))

    def test_future_schema_is_rejected_before_migration(self):
        self.schema, self.schema_version = True, module.R3_VERSION + 1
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
        for index, port in enumerate(module.DEMO_PORTS):
            text = module.config_path(f'Bridge.BmsModbus.Serial.maxiems-modbus{index}').read_text()
            self.assertIn(f'id="modbus{index}"', text)
            self.assertIn(f'portName="{port}"', text)
        self.assertFalse(module.config_path(f'{module.BMS_BRIDGE_FACTORY}.maxiems-modbus2').exists())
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

        for index, port in enumerate(module.DEMO_PORTS):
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
