import socket
import socketserver
import sys
from contextlib import ExitStack
from io import BytesIO
from ipaddress import ip_address
from select import select
from struct import pack, unpack, error as StructError


def address(read):
    kind = read(1)[0]
    if kind == 1:
        host = socket.inet_ntop(socket.AF_INET, read(4))
    elif kind == 4:
        host = socket.inet_ntop(socket.AF_INET6, read(16))
    elif kind == 3:
        host = read(read(1)[0]).decode('ascii')
    else:
        raise ValueError('ATYP')
    return host, unpack('!H', read(2))[0]


def encode(addr):
    ip = ip_address(addr[0])
    return (b'\x01' if ip.version == 4 else b'\x04') + ip.packed + pack('!H', addr[1])


def forward_tcp(client, dest):
    try:
        remote = socket.create_connection(dest, timeout=12)
    except OSError as error:
        code = 5 if isinstance(error, ConnectionRefusedError) else 4
        client.sendall(bytes([5, code, 0, 1]) + bytes(6))
        return
    with remote:
        remote.settimeout(None)
        client.sendall(b'\x05\x00\x00' + encode(remote.getsockname()))
        peers = {client: remote, remote: client}
        while peers:
            for src in select(list(peers), [], [])[0]:
                data = src.recv(65536)
                if data:
                    peers[src].sendall(data)
                else:
                    peers.pop(src).shutdown(socket.SHUT_WR)


def forward_udp(client):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as relay, ExitStack() as stack:
        relay.bind((client.getsockname()[0], 0))
        client.sendall(b'\x05\x00\x00' + encode(relay.getsockname()))
        peer_ip = client.getpeername()[0]
        peer = None
        targets = {}
        while True:
            for src in select([client, relay, *targets.values()], [], [])[0]:
                if src is client:
                    return
                try:
                    data, sender = src.recvfrom(65535)
                    if src is not relay:
                        relay.sendto(b'\0\0\0' + encode(sender) + data, peer)
                        continue
                    if sender[0] != peer_ip or (peer and sender != peer) or data[:3] != b'\0\0\0':
                        continue
                    packet = BytesIO(data[3:])
                    dest = address(packet.read)
                    peer = sender
                    if dest not in targets:
                        info = socket.getaddrinfo(*dest, type=socket.SOCK_DGRAM)[0]
                        out = stack.enter_context(socket.socket(info[0], socket.SOCK_DGRAM))
                        out.connect(info[4])
                        targets[dest] = out
                    targets[dest].send(packet.read())
                except (OSError, ValueError, IndexError, StructError):
                    continue


class Socks5(socketserver.BaseRequestHandler):
    def handle(self):
        if not ip_address(self.client_address[0]).is_private:
            return
        client = self.request
        client.settimeout(15)

        def read(n):
            data = b''
            while len(data) < n:
                chunk = client.recv(n - len(data))
                if not chunk:
                    raise EOFError
                data += chunk
            return data

        try:
            version, count = read(2)
            if version != 5 or 0 not in read(count):
                client.sendall(b'\x05\xff')
                return
            client.sendall(b'\x05\x00')
            version, command, reserved = read(3)
            if version != 5 or reserved:
                return
            try:
                dest = address(read)
            except ValueError:
                client.sendall(b'\x05\x08\x00\x01' + bytes(6))
                return
            client.settimeout(None)
            if command == 1:
                forward_tcp(client, dest)
            elif command == 3:
                forward_udp(client)
            else:
                client.sendall(b'\x05\x07\x00\x01' + bytes(6))
        except (OSError, EOFError, ValueError):
            return


if __name__ == '__main__':
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 1080
    host = sys.argv[2] if len(sys.argv) > 2 else '0.0.0.0'
    with socketserver.ThreadingTCPServer((host, port), Socks5) as server:
        server.daemon_threads = True
        print(f'SOCKS5 {host}:{port} (LAN, no authentication)', flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
