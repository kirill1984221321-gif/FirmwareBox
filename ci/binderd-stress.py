#!/usr/bin/env python3
"""Protocol-level Binder stress test against the real native binderd executable."""
import array
import os
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import time

MAGIC = 0x53420000
MAX_FDS = 253
SB_HELLO, SB_SET_CTX_MGR, SB_SET_MAX_THREADS, SB_TRANSACT, SB_REPLY = 1, 2, 3, 4, 5
SB_REF, SB_REF_DONE, SB_LOOPER, SB_DEATH, SB_DEAD_DONE = 6, 7, 8, 9, 10
SB_WAIT, SB_UNWAIT, SB_BYE, SB_ASYNC_DONE, SB_NODE_FREE = 11, 12, 13, 14, 15
SB_R_OK, SB_R_ERROR, SB_R_TRANSACTION, SB_R_REPLY = 64, 65, 66, 67
SB_R_COMPLETE, SB_R_DEAD_REPLY, SB_R_REF, SB_R_SPAWN, SB_R_DEAD_BINDER, SB_R_CLEAR_DEATH_DONE, SB_R_ACK = 68, 69, 71, 72, 73, 74, 75
TF_ONE_WAY, TF_ACCEPT_FDS = 1, 16
BINDER, HANDLE, FD = 0x73622A85, 0x73682A85, 0x66642A85
HEADER = struct.Struct("<IHHII")
TXN = struct.Struct("<IIIIIIQQQQ")
OBJ = struct.Struct("<IIII")
PC = struct.Struct("<IIQQ")
TIMEOUT = 4.0

def frame(sock, kind, body=b"", fds=()):
    h = HEADER.pack(16 + len(body), kind, len(fds), os.getpid(), MAGIC)
    if fds:
        rights = array.array("i", fds)
        sent = sock.sendmsg([h, body], [(socket.SOL_SOCKET, socket.SCM_RIGHTS, rights)])
        if sent < len(h) + len(body):
            sock.sendall((h + body)[sent:])
    else:
        sock.sendall(h + body)

def recv_exact(sock, count):
    out = bytearray()
    while len(out) < count:
        part = sock.recv(count - len(out))
        if not part:
            raise AssertionError("Binder daemon closed a client connection")
        out += part
    return bytes(out)

def recv_frame(sock, timeout=TIMEOUT):
    sock.settimeout(timeout)
    head = bytearray()
    received_fds = []
    while len(head) < 16:
        data, anc, flags, addr = sock.recvmsg(16 - len(head), socket.CMSG_SPACE(MAX_FDS * 4))
        if not data:
            raise AssertionError("Binder daemon closed before a response")
        head += data
        if flags & socket.MSG_CTRUNC:
            raise AssertionError("SCM_RIGHTS response was truncated")
        for level, kind, raw in anc:
            if level == socket.SOL_SOCKET and kind == socket.SCM_RIGHTS:
                values = array.array("i")
                values.frombytes(raw[:len(raw) - len(raw) % values.itemsize])
                received_fds.extend(values.tolist())
    length, kind, nfds, tid, flags = HEADER.unpack(head)
    if length < 16 or length > 4 * 1024 * 1024:
        raise AssertionError("invalid Binder response frame length")
    if flags & 0xFFFF0000 != MAGIC:
        raise AssertionError("Binder response magic mismatch")
    body = recv_exact(sock, length - 16)
    if len(received_fds) != nfds:
        for fd in received_fds:
            os.close(fd)
        raise AssertionError(f"SCM_RIGHTS count mismatch: header={nfds}, actual={len(received_fds)}")
    return kind, body, received_fds

def expect(sock, wanted, timeout=TIMEOUT):
    kind, body, fds = recv_frame(sock, timeout)
    if kind != wanted:
        for fd in fds:
            os.close(fd)
        raise AssertionError(f"expected Binder response {wanted}, got {kind}")
    return body, fds

def expect_closed(sock, timeout=TIMEOUT):
    sock.settimeout(timeout)
    if sock.recv(1) != b"":
        raise AssertionError("Binder accepted a command before HELLO")

def drain_ack(sock):
    seen = set()
    refs = []
    deadline = time.monotonic() + TIMEOUT
    while not {SB_R_ACK, SB_R_COMPLETE}.issubset(seen):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError(f"timed out waiting for ACK/COMPLETE, got {seen}")
        kind, body, fds = recv_frame(sock, remaining)
        for fd in fds:
            os.close(fd)
        if kind == SB_R_REF:
            refs.append(body)
        seen.add(kind)
    return refs

def hello(sock, virtual_pid):
    frame(sock, SB_HELLO, struct.pack("<IIII", virtual_pid, os.getuid(), os.getgid(), 1))
    expect(sock, SB_R_OK)

def transaction(handle, code, flags, data=b"", offsets=b""):
    header = TXN.pack(handle, code, flags, 0, 0, 0, 0, 0, len(data), len(offsets))
    return header + data + offsets

def send_fd_transaction(sock, fd, code):
    data = OBJ.pack(FD, 0, 0, 0)
    body = transaction(0, code, TF_ACCEPT_FDS, data, struct.pack("<Q", 0))
    frame(sock, SB_TRANSACT, body, [fd])

def main():
    daemon = os.path.abspath(sys.argv[1])
    with tempfile.TemporaryDirectory(prefix="binderd-stress-") as td:
        path = os.path.join(td, "binder.sock")
        log = open(os.path.join(td, "binderd.log"), "wb")
        env = os.environ.copy()
        env["BINDERD_RELEASE"] = "1"
        env["BINDERD_TRACE"] = "1"
        proc = subprocess.Popen([daemon, path], stdout=log, stderr=subprocess.STDOUT, env=env)
        a = b = b_looper = None
        try:
            deadline = time.monotonic() + 5
            while not os.path.exists(path) and time.monotonic() < deadline:
                if proc.poll() is not None:
                    raise AssertionError("binderd exited before creating its socket")
                time.sleep(0.02)
            assert os.path.exists(path), "binderd socket was not created"

            # Connections cannot issue Binder commands until HELLO identifies
            # their guest process.
            pre_hello = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            pre_hello.connect(path)
            frame(pre_hello, SB_SET_CTX_MGR)
            expect_closed(pre_hello)
            pre_hello.close()

            a = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            a.connect(path)
            hello(a, 41001)
            frame(a, SB_SET_CTX_MGR)
            expect(a, SB_R_OK)

            # The context manager is unique; a second process must get EBUSY.
            duplicate_manager = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            duplicate_manager.connect(path)
            hello(duplicate_manager, 41004)
            frame(duplicate_manager, SB_SET_CTX_MGR)
            expect(duplicate_manager, SB_R_ERROR)
            duplicate_manager.close()
            frame(a, SB_SET_MAX_THREADS, struct.pack("<I", 2))
            frame(a, SB_LOOPER, struct.pack("<I", 1))
            frame(a, SB_WAIT)

            b = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            b.connect(path)
            hello(b, 41002)
            # Keep the transaction connection separate from the owner's idle looper.
            b_looper = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            b_looper.connect(path)
            hello(b_looper, 41002)
            frame(b_looper, SB_LOOPER, struct.pack("<I", 1))
            frame(b_looper, SB_WAIT)

            # Send an FD and a local Binder object in one parcel. The receiver must
            # get a valid descriptor and a translated handle for the nested call.
            read_fds = []
            data_parts = []
            for i in range(9):
                read_fd, write_fd = os.pipe()
                os.write(write_fd, bytes([65 + i]))
                os.close(write_fd)
                read_fds.append(read_fd)
                data_parts.append(OBJ.pack(FD, 0, 0, 0))
            data = b"".join(data_parts) + OBJ.pack(BINDER, 0, 0x12345000, 0xABCDEF00)
            offsets = struct.pack("<10Q", *[i * 16 for i in range(10)])
            body = transaction(0, 100, TF_ACCEPT_FDS, data, offsets)
            frame(b, SB_TRANSACT, body, read_fds)
            for fd in read_fds:
                os.close(fd)
            refs = drain_ack(b)
            for ref_body in refs:
                frame(b, SB_REF_DONE, ref_body)

            response_body, received = expect(a, SB_R_TRANSACTION)
            assert len(received) == 9, f"expected nine passed FDs, got {len(received)}"
            for i, fd in enumerate(received):
                assert os.read(fd, 1) == bytes([65 + i]), f"passed FD {i} lost its pipe data"
                os.close(fd)

            txn = TXN.unpack_from(response_body)
            data_size, offsets_size = txn[8], txn[9]
            payload = response_body[TXN.size:TXN.size + data_size]
            binder = OBJ.unpack_from(payload, 9 * 16)
            assert binder[0] == HANDLE and binder[2] > 0, f"Binder object was not translated to a handle: {binder}"
            handle = binder[2]

            # BC_FREE_BUFFER releases only the temporary buffer pin, not a
            # persistent strong/weak handle reference. Once the pin is gone,
            # the daemon may release its owner-side references.
            frame(a, SB_REF, struct.pack("<II", 4, handle))
            owner_ops = []
            for index in range(2):
                owner_ref, owner_fds = expect(b_looper, SB_R_REF)
                assert not owner_fds
                owner_ops.append(PC.unpack(owner_ref)[0])
                if index == 0:
                    # Binder loopers consume one work item per wait cycle.
                    frame(b_looper, SB_WAIT)
            assert sorted(owner_ops) == [2, 3], f"buffer pin did not release owner refs: {owner_ops}"

            death_cookie = 0xDEADBEEF12345678
            # Repeated request/clear cycles must free the death-watch allocations.
            for i in range(24):
                cookie = death_cookie + i
                frame(a, SB_DEATH, struct.pack("<IIQ", 0, handle, cookie))
                frame(a, SB_DEATH, struct.pack("<IIQ", 1, handle, cookie))
                cleared, fds = expect(a, SB_R_CLEAR_DEATH_DONE)
                assert not fds and struct.unpack("<Q", cleared)[0] == cookie
            frame(a, SB_DEATH, struct.pack("<IIQ", 0, handle, death_cookie))

            # Nested synchronous call from A back to the original B transaction
            # sender. Returning B's handle as an object exercises home translation
            # and the transaction-buffer NODE_FREE accounting path.
            returned_handle = OBJ.pack(HANDLE, 0, handle, 0)
            nested = transaction(handle, 101, 0, returned_handle, struct.pack("<Q", 0))
            frame(a, SB_TRANSACT, nested)
            drain_ack(a)
            kind, nested_body, nested_fds = recv_frame(b)
            assert kind == SB_R_TRANSACTION, f"expected nested Binder call, got {kind}"
            for fd in nested_fds:
                os.close(fd)
            nested_txn = TXN.unpack_from(nested_body)
            nested_data = nested_body[TXN.size:TXN.size + nested_txn[8]]
            returned = OBJ.unpack_from(nested_data)
            assert returned[0] == BINDER, f"home object was not translated back: {returned}"
            frame(b, SB_NODE_FREE, PC.pack(1, 0, returned[2], returned[3]))

            # A's only looper is blocked awaiting B's nested reply. A second
            # client queues work for A; the daemon must request another looper.
            frame(a, SB_WAIT)
            c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            c.connect(path)
            hello(c, 41003)
            frame(c, SB_TRANSACT, transaction(0, 150, 0))
            drain_ack(c)
            expect(a, SB_R_SPAWN)
            frame(a, SB_UNWAIT)

            a2 = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            a2.connect(path)
            hello(a2, 41001)
            frame(a2, SB_LOOPER, struct.pack("<I", 0))
            frame(a2, SB_WAIT)
            expect(a2, SB_R_TRANSACTION)
            frame(a2, SB_REPLY, transaction(0, 0, 0))
            drain_ack(a2)
            expect(c, SB_R_REPLY)
            c.close()

            frame(b, SB_REPLY, transaction(0, 0, 0))
            drain_ack(b)
            expect(a, SB_R_REPLY)

            # Complete the original synchronous request.
            frame(a, SB_REPLY, transaction(0, 0, 0))
            drain_ack(a)
            expect(b, SB_R_REPLY)
            frame(a2, SB_BYE)
            a2.close()

            # Exercise one-way serialization and its explicit completion signal.
            frame(a, SB_WAIT)
            frame(b, SB_TRANSACT, transaction(0, 102, TF_ONE_WAY))
            drain_ack(b)
            expect(a, SB_R_TRANSACTION)
            frame(a, SB_ASYNC_DONE)

            # Repeated FD transfers and sync replies catch descriptor leaks and
            # queue lifetime errors under repeated traffic.
            for i in range(32):
                frame(a, SB_WAIT)
                rfd, wfd = os.pipe()
                os.write(wfd, bytes([i]))
                os.close(wfd)
                send_fd_transaction(b, rfd, 200 + i)
                os.close(rfd)
                drain_ack(b)
                _, fds = expect(a, SB_R_TRANSACTION)
                assert len(fds) == 1 and os.read(fds[0], 1) == bytes([i])
                os.close(fds[0])
                frame(a, SB_REPLY, transaction(0, 0, 0))
                drain_ack(a)
                expect(b, SB_R_REPLY)

            # B's disconnect must deliver the registered death notification.
            frame(a, SB_WAIT)
            b.close()
            b = None
            death, fds = expect(a, SB_R_DEAD_BINDER, timeout=5)
            assert not fds and struct.unpack("<Q", death)[0] == death_cookie
            frame(a, SB_DEAD_DONE, struct.pack("<Q", death_cookie))

            # A sync transaction queued for an idle process must fail promptly
            # if its last Binder connection disappears before delivery.
            c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            c.connect(path)
            hello(c, 41003)
            frame(c, SB_TRANSACT, transaction(0, 999, 0))
            drain_ack(c)
            a.close()
            a = None
            expect(c, SB_R_DEAD_REPLY)
            c.close()

            # Invalid message types must be rejected without taking down the daemon.
            bad = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            bad.connect(path)
            bad.sendall(HEADER.pack(16, 0x7FFF, 0, os.getpid(), MAGIC))
            bad.close()
            time.sleep(0.05)
            assert proc.poll() is None, "malformed client frame killed binderd"

            # Repeated client lifecycle / FD cleanup.
            baseline = len(os.listdir(f"/proc/{proc.pid}/fd"))
            for i in range(120):
                c = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
                c.connect(path)
                hello(c, 50000 + i)
                frame(c, SB_BYE)
                c.close()
            time.sleep(0.25)
            after = len(os.listdir(f"/proc/{proc.pid}/fd"))
            assert after <= baseline + 1, f"daemon FD leak: before={baseline}, after={after}"
            assert proc.poll() is None, "binderd exited during stress test"
            print(f"BINDER_STRESS_OK fd_baseline={baseline} fd_after={after} fd_transfers=41 client_cycles=120")
        finally:
            for client in (a, b, b_looper):
                if client:
                    try:
                        client.close()
                    except OSError:
                        pass
            if proc.poll() is None:
                proc.send_signal(signal.SIGTERM)
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait()
            log.close()
            print("BINDERD_TRACE_LOG_BEGIN")
            print(open(log.name, "rb").read().decode("utf-8", "replace"))
            print("BINDERD_TRACE_LOG_END")
            if proc.returncode not in (0, -signal.SIGTERM):
                raise AssertionError(f"binderd exited unexpectedly with {proc.returncode}; see {td}/binderd.log")

if __name__ == "__main__":
    main()
