#!/usr/bin/env python3
"""Run the real Lonhand task classes against an isolated RTU pseudo-terminal."""
import os
from pathlib import Path
import select
import shutil
import struct
import subprocess
import tempfile
import termios
import threading
import time
import tty

ROOT = next(parent for parent in Path(__file__).resolve().parents if (parent / 'gradlew').is_file() and (parent / 'settings.gradle').is_file())
LOG = Path('/tmp/lonhand-io-wire-test.log')


def crc16(data):
    crc = 0xffff
    for byte in data:
        crc ^= byte
        for _ in range(8):
            crc = (crc >> 1) ^ (0xa001 if crc & 1 else 0)
    return struct.pack('<H', crc)


def main():
    directory = Path(tempfile.mkdtemp(prefix='io-lonhand-pty-'))
    master, slave = os.openpty()
    tty.setraw(master)
    tty.setraw(slave)
    port = os.ttyname(slave)
    assert port.startswith('/dev/pts/')
    (directory / 'fixture-owner').write_text(f'lonhand-io-pty-v1\n{port}\n')
    (directory / 'trace').write_text('')
    (directory / 'control').write_text('initial 254 NORMAL\n')
    stop = threading.Event()
    hung_up = threading.Event()
    errors = []

    def emulator():
        buffer = bytearray()
        previous_case = None
        coils = 5
        try:
            while not stop.is_set():
                readable, _, _ = select.select([master], [], [], .1)
                if not readable:
                    continue
                chunk = os.read(master, 1024)
                if not chunk:
                    continue
                buffer.extend(chunk)
                while len(buffer) >= 8:
                    frame = bytes(buffer[:8])
                    del buffer[:8]
                    case, configured, mode = (directory / 'control').read_text().split()
                    if case != previous_case:
                        coils = 5
                        previous_case = case
                    unit, function, address, value = struct.unpack('>BBHH', frame[:6])
                    valid = crc16(frame[:6]) == frame[6:]
                    with (directory / 'trace').open('a') as trace:
                        trace.write(f'{case} {unit} {function} {address} {value} crc={"valid" if valid else "invalid"} raw={frame.hex()}\n')
                    if not valid or unit != int(configured):
                        continue
                    if mode == 'UNPLUG':
                        os.close(master)
                        os.close(slave)
                        hung_up.set()
                        return
                    if function in (1, 2):
                        assert address == 0 and value == 4, (address, value)
                        if mode == 'TIMEOUT_READ' and function == 1:
                            continue
                        if mode == 'EXCEPTION_INPUT' and function == 2:
                            payload = bytes([unit, 0x82, 2])
                        else:
                            payload = bytes([unit, function, 1, coils if function == 1 else 10])
                        response = payload + crc16(payload)
                        if mode == 'BAD_CRC_READ' and function == 1:
                            response = response[:-1] + bytes([response[-1] ^ 1])
                    elif function == 5:
                        assert address in range(4) and value in (0, 0xff00), (address, value)
                        coils = coils | (1 << address) if value else coils & ~(1 << address)
                        if mode == 'DROP_WRITE':
                            continue
                        response = frame
                    else:
                        raise AssertionError(f'Unexpected function {function}')
                    time.sleep(.003)
                    os.write(master, response)
        except Exception as error:
            errors.append(repr(error))

    thread = threading.Thread(target=emulator, daemon=True)
    thread.start()
    init = directory / 'wire-tests.gradle'
    init.write_text('''allprojects {
    tasks.withType(Test).configureEach {
        if (project.name == 'io.openems.edge.bms.service') {
            maxParallelForks = 1
            outputs.upToDateWhen { false }
            reports.junitXml.required = true
            testLogging { events 'passed', 'failed', 'skipped'; exceptionFormat 'full' }
            afterSuite { descriptor, result ->
                if (!descriptor.parent) {
                    println("WIRE_RESULT tests=${result.testCount} failures=${result.failedTestCount} skipped=${result.skippedTestCount}")
                    if (result.testCount != 4 || result.skippedTestCount != 0) throw new GradleException('Expected four real PTY tests without skips')
                }
            }
        }
    }
}
''')
    env = os.environ.copy()
    for key in ['BMS_TEST_POSTGRES_URL', 'BMS_TEST_POSTGRES_USER', 'BMS_TEST_POSTGRES_PASSWORD']:
        env.pop(key, None)
    env['BMS_IO_TEST_SERIAL_PORT'] = port
    env['BMS_IO_TEST_FIXTURE_DIR'] = str(directory)
    command = ['bash', './gradlew', ':io.openems.edge.bms.service:test', '--tests',
        'io.openems.edge.bms.service.io.implement.LonhandIoSerialIntegrationTest',
        '--offline', '--no-daemon', '--max-workers=2', '--console=plain', '--init-script', str(init)]
    try:
        with LOG.open('w') as log:
            result = subprocess.run(command, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT, timeout=300)
        if errors:
            raise AssertionError(errors)
        trace = (directory / 'trace').read_text()
        Path('/tmp/lonhand-io-wire-trace.log').write_text(trace)
        if result.returncode == 0:
            assert hung_up.is_set(), 'The final test must exercise actual PTY hangup'
            assert len(trace.splitlines()) == 29, 'Unexpected retries or missing RTU frames'
        print(f'PTY RTU tests exit={result.returncode}; traceFrames={len(trace.splitlines())}; log={LOG}')
        if result.returncode:
            print('\n'.join(LOG.read_text().splitlines()[-90:]))
        return result.returncode
    finally:
        stop.set()
        thread.join(2)
        if not hung_up.is_set():
            os.close(master)
            os.close(slave)
        shutil.rmtree(directory)


if __name__ == '__main__':
    raise SystemExit(main())
