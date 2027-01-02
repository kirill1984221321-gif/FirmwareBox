#!/usr/bin/env python3
"""Repeated native init Boot/Stop test with touch and property socket traffic."""
import os
import signal
import socket
import struct
import subprocess
import tempfile
import time

def wait_for(path, proc, timeout=4):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if proc.poll() is not None:
            raise AssertionError(f"init exited early: {proc.returncode}")
        if os.path.exists(path):
            return
        time.sleep(0.01)
    raise AssertionError(f"init did not create {path}")

def property_value(path, key):
    try:
        data = open(path, "rb").read()
        count = struct.unpack_from("<I", data, 0)[0]
        for i in range(min(count, 247)):
            name, serial, value = struct.unpack_from("<32sI92s", data, 1024 + i * 128)
            if name.split(b"\\0", 1)[0].decode() == key:
                return value.split(b"\\0", 1)[0].decode()
    except (OSError, ValueError, struct.error):
        pass
    return None

def wait_property(path, key, wanted, proc, timeout=3):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if proc.poll() is not None:
            raise AssertionError(f"init exited while waiting for {key}={wanted}")
        if property_value(path, key) == wanted:
            return
        time.sleep(0.02)
    raise AssertionError(f"property {key} did not become {wanted}; got {property_value(path, key)}")

def group_members(pgid):
    members = []
    for item in os.listdir("/proc"):
        if not item.isdigit():
            continue
        try:
            stat = open(f"/proc/{item}/stat").read()
            fields = stat[stat.rfind(")") + 2:].split()
            state, group = fields[0], int(fields[2])
            if group == pgid and state != "Z":
                members.append((int(item), state))
        except (OSError, ValueError, IndexError):
            continue
    return members

def main():
    init = os.path.abspath("out/init-asan")
    cycles = 8
    fd_start = len(os.listdir("/proc/self/fd"))
    with tempfile.TemporaryDirectory(prefix="fw-init-restart-") as td:
        engine = os.path.join(td, "engine")
        with open(engine, "w") as f:
            f.write("#!/bin/sh\nexec /bin/sleep 60\n")
        os.chmod(engine, 0o755)
        for i in range(cycles):
            root = os.path.join(td, f"guest-{i}")
            os.makedirs(os.path.join(root, "system", "bin"), exist_ok=True)
            os.makedirs(os.path.join(root, "system", "lib"), exist_ok=True)
            for name in ("default.prop", "init.goldfish.rc"):
                open(os.path.join(root, name), "w").close()
            with open(os.path.join(root, "extra.rc"), "w") as rc:
                rc.write('on boot && property:sys.fwbox.boot_action=1\\n    setprop sys.fwbox.compound_trigger fired\\n')
            with open(os.path.join(root, "init.rc"), "w") as rc:
                rc.write('import /extra.rc\\non boot\\n    setprop sys.fwbox.boot_action 1\\n    setprop sys.fwbox.quoted "hello world"\\n    class_start core\\non property:sys.fwbox.boot_action=1\\n    setprop sys.fwbox.property_action fired\\nservice test-service /system/bin/test-service\\n    class core\\n')
            os.makedirs(os.path.join(root, "system"), exist_ok=True)
            open(os.path.join(root, "system", "build.prop"), "w").close()
            env = os.environ.copy()
            env.update({
                "INIT_QUIT_ON_EOF": "1",
                "ASAN_OPTIONS": "detect_leaks=0:abort_on_error=1:log_path=" + os.path.join(td, f"asan-{i}"),
                "UBSAN_OPTIONS": "halt_on_error=1:print_stacktrace=1",
            })
            proc = subprocess.Popen(
                [init, root, engine, "test-service"],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                env=env, start_new_session=True
            )
            try:
                input_path = os.path.join(root, "dev", "socket", "input")
                prop_path = os.path.join(root, "dev", "socket", "property_service")
                area_path = os.path.join(root, "dev", "__properties__")
                wait_for(input_path, proc)
                wait_for(prop_path, proc)
                wait_property(area_path, "sys.fwbox.boot_action", "1", proc)
                wait_property(area_path, "sys.fwbox.property_action", "fired", proc)
                wait_property(area_path, "sys.fwbox.compound_trigger", "fired", proc)
                wait_property(area_path, "sys.fwbox.quoted", "hello world", proc)
                wait_property(area_path, "init.svc.test-service", "running", proc)

                # Connect before writing: init forwards app input records to this socket.
                guest_input = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                guest_input.settimeout(7)
                guest_input.connect(input_path)
                time.sleep(0.03)
                event = struct.pack("<iiHHi", 0, 0, 3, 0x35, 123)
                proc.stdin.write(event)
                proc.stdin.flush()
                assert guest_input.recv(len(event)) == event, "touch event was not forwarded intact"
                guest_input.close()

                prop = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                prop.settimeout(2)
                prop.connect(prop_path)
                prop.sendall(struct.pack("<I32s92s", 1, b"ctl.stop", b"test-service"))
                prop.close()
                wait_property(area_path, "init.svc.test-service", "stopped", proc)
                prop = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                prop.settimeout(2)
                prop.connect(prop_path)
                prop.sendall(struct.pack("<I32s92s", 1, b"ctl.start", b"test-service"))
                prop.close()
                wait_property(area_path, "init.svc.test-service", "running", proc)

                # Closing the app-to-init stream is the real Stop path: init kills
                # its process group, including the fake long-running guest service.
                proc.stdin.close()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid, signal.SIGKILL)
                    proc.wait(timeout=2)
                    raise AssertionError(f"init cycle {i} did not stop promptly")
                assert proc.returncode == -signal.SIGKILL, f"unexpected init stop status {proc.returncode}"
                end = time.monotonic() + 1.5
                members = group_members(proc.pid)
                while members and time.monotonic() < end:
                    time.sleep(0.05)
                    members = group_members(proc.pid)
                assert not members, f"guest processes survived Stop cycle {i}: {members}"
            finally:
                if proc.poll() is None:
                    try:
                        os.killpg(proc.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    proc.wait(timeout=2)
                if proc.stdout:
                    proc.stdout.close()
        fd_end = len(os.listdir("/proc/self/fd"))
        asan_logs = [p for p in os.listdir(td) if p.startswith("asan-")]
        assert not asan_logs, f"ASan/UBSan reported init errors: {asan_logs}"
        assert fd_end <= fd_start + 1, f"init test leaked parent FDs: {fd_start} -> {fd_end}"
    print(f"INIT_RESTART_OK cycles={cycles} touch=forwarded property=accepted fd_before={fd_start} fd_after={fd_end}")

if __name__ == "__main__":
    main()
