#!/usr/bin/env python3
"""SOCKS5 UDP ASSOCIATE smoke test (RFC 1928).

Kullanım:
  python3 tools/test-socks5-udp.py <proxy-ip> [--port 1080]

Varsayılan olarak UDP 1.1.1.1:53 üzerinden example.com A kaydı sorar.
Sunucu tarafında VpnShare SOCKS5 UDP relay çalışıyor olmalı.
"""
import argparse
import socket
import struct
import sys


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("SOCKS5 connection closed")
        buf += chunk
    return buf


def socks5_handshake(host: str, port: int, timeout: float) -> socket.socket:
    s = socket.create_connection((host, port), timeout=timeout)
    s.sendall(b"\x05\x01\x00")  # VER, NMETHODS=1, METHOD=no-auth
    ver, method = recv_exact(s, 2)
    if ver != 5 or method != 0:
        raise RuntimeError(f"method negotiation failed: ver={ver} method={method}")
    return s


def udp_associate(s: socket.socket) -> tuple[str, int]:
    # VER=5, CMD=3, RSV=0, ATYP=1, DST=0.0.0.0:0
    s.sendall(b"\x05\x03\x00\x01\x00\x00\x00\x00\x00\x00")
    r = recv_exact(s, 10)
    ver, rep, rsv, atyp = r[0], r[1], r[2], r[3]
    if ver != 5 or rep != 0:
        raise RuntimeError(f"UDP ASSOCIATE failed: ver={ver} rep={rep}")
    if atyp == 1:
        addr = socket.inet_ntoa(r[4:8])
        port = struct.unpack("!H", r[8:10])[0]
    elif atyp == 4:
        addr = socket.inet_ntop(socket.AF_INET6, r[4:20])
        port = struct.unpack("!H", r[20:22])[0]
    else:
        raise RuntimeError(f"unexpected BND ATYP: {atyp}")
    return addr, port


def build_udp(dst_host: str, dst_port: int, payload: bytes) -> bytes:
    try:
        addr = b"\x01" + socket.inet_aton(dst_host)  # ATYP=IPv4
    except OSError:
        h = dst_host.encode("idna")
        if len(h) > 255:
            raise ValueError("domain too long")
        addr = b"\x03" + bytes([len(h)]) + h  # ATYP=domain
    # RSV(2) + FRAG(1) + ATYP + ADDR + PORT + DATA
    return b"\x00\x00\x00" + addr + struct.pack("!H", dst_port) + payload


def parse_udp(pkt: bytes) -> tuple[str, int, bytes]:
    if len(pkt) < 10:
        raise ValueError(f"short UDP packet: {len(pkt)}")
    frag = pkt[2]
    if frag != 0:
        raise ValueError(f"fragmented UDP not supported: FRAG={frag}")
    atyp = pkt[3]
    if atyp == 1:
        host = socket.inet_ntoa(pkt[4:8])
        off = 8
    elif atyp == 3:
        length = pkt[4]
        host = pkt[5:5 + length].decode("idna", "replace")
        off = 5 + length
    elif atyp == 4:
        host = socket.inet_ntop(socket.AF_INET6, pkt[4:20])
        off = 20
    else:
        raise ValueError(f"unexpected ATYP: {atyp}")
    port = struct.unpack("!H", pkt[off:off + 2])[0]
    return host, port, pkt[off + 2:]


def dns_a_query(name: str) -> bytes:
    tid = b"\x12\x34"
    flags = b"\x01\x00"  # standard query, recursion desired
    header = tid + flags + b"\x00\x01\x00\x00\x00\x00\x00\x00"
    qname = b"".join(bytes([len(p)]) + p.encode("ascii") for p in name.split(".")) + b"\x00"
    return header + qname + b"\x00\x01\x00\x01"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("proxy")
    ap.add_argument("--port", type=int, default=1080)
    ap.add_argument("--target", default="1.1.1.1", help="UDP hedefi (IP)")
    ap.add_argument("--target-port", type=int, default=53)
    ap.add_argument("--domain", default="example.com")
    ap.add_argument("--timeout", type=float, default=8.0)
    args = ap.parse_args()

    tcp = socks5_handshake(args.proxy, args.port, args.timeout)
    try:
        bnd_host, bnd_port = udp_associate(tcp)
        print(f"UDP ASSOCIATE ok: {bnd_host}:{bnd_port}")

        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        udp.settimeout(args.timeout)
        try:
            packet = build_udp(args.target, args.target_port, dns_a_query(args.domain))
            udp.sendto(packet, (bnd_host, bnd_port))
            data, src = udp.recvfrom(4096)
            host, port, payload = parse_udp(data)
            print(f"UDP yanıt: {host}:{port} ({len(payload)} bayt)")
            if len(payload) < 12:
                print("FAIL: kısa DNS yanıtı", file=sys.stderr)
                return 1
            rcode = payload[3] & 0x0F
            ancount = struct.unpack("!H", payload[6:8])[0]
            print(f"DNS rcode={rcode} answers={ancount}")
            if rcode != 0 or ancount == 0:
                print("FAIL: DNS yanıtı başarısız", file=sys.stderr)
                return 1
            print("PASS")
            return 0
        finally:
            udp.close()
    finally:
        tcp.close()


if __name__ == "__main__":
    sys.exit(main())
