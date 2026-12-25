#!/usr/bin/env python3
"""极简 Source RCON 客户端，仅用于开服后执行测试命令。"""
import socket, struct, sys

class Rcon:
    def __init__(self, host, port, password):
        self.sock = socket.create_connection((host, port), timeout=10)
        self.req_id = 1
        self._send(3, password)
        self._recv()

    def _send(self, typ, body):
        payload = struct.pack("<ii", self.req_id, typ) + body.encode("utf-8") + b"\x00\x00"
        self.sock.sendall(struct.pack("<i", len(payload)) + payload)
        self.req_id += 1

    def _recv(self):
        raw = b""
        while len(raw) < 4:
            chunk = self.sock.recv(4 - len(raw))
            if not chunk:
                raise EOFError("rcon closed")
            raw += chunk
        size = struct.unpack("<i", raw)[0]
        data = b""
        while len(data) < size:
            chunk = self.sock.recv(size - len(data))
            if not chunk:
                raise EOFError("rcon closed")
            data += chunk
        rid, typ = struct.unpack("<ii", data[:8])
        return data[8:-2].decode("utf-8", "replace")

    def cmd(self, command):
        self._send(2, command)
        return self._recv()

    def close(self):
        self.sock.close()

if __name__ == "__main__":
    host = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 25575
    password = sys.argv[3] if len(sys.argv) > 3 else "clai"
    r = Rcon(host, port, password)
    try:
        for command in sys.argv[4:]:
            print(">>>", command)
            print(r.cmd(command))
    finally:
        r.close()
