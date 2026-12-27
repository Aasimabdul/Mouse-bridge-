"""Stands in for the Windows receiver in CI: accepts the app and logs its packets.

Its Wi-Fi encryption is an independent implementation, so the emulator run
checks that the app really speaks the protocol in PROTOCOL.md.
"""
import hashlib
import hmac
import itertools
import os
import socket
import threading

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

KEY = b"DEMO123456789ABC"


def exactly(client, count):
    data = b""
    while len(data) < count:
        chunk = client.recv(count - len(data))
        if not chunk:
            raise ConnectionError
        data += chunk
    return data


def encrypted(client):
    """Yields decrypted frames; replies 'K' after the first one."""
    client_nonce = exactly(client, 16)
    server_nonce = os.urandom(16)
    client.sendall(server_nonce)
    opener, sealer = (
        AESGCM(hmac.new(KEY, label + client_nonce + server_nonce, hashlib.sha256).digest())
        for label in (b"bridge c2s", b"bridge s2c")
    )
    received = sent = 0

    def send(data):
        nonlocal sent
        sealed = sealer.encrypt(sent.to_bytes(12, "big"), data, None)
        sent += 1
        client.sendall(len(sealed).to_bytes(2, "big") + sealed)

    def frames():
        nonlocal received
        while True:
            sealed = exactly(client, int.from_bytes(exactly(client, 2), "big"))
            plain = opener.decrypt(received.to_bytes(12, "big"), sealed, None)
            if received == 0:
                send(b"K")
                print("wifi-session-authenticated", flush=True)
            received += 1
            yield plain

    return frames(), send

server = socket.socket()
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
server.bind(("127.0.0.1", 5000))
server.listen()


def serve(client):
    chunks = iter(lambda: client.recv(256), b"")
    send = client.sendall
    data = b""
    try:
        first = exactly(client, 7)
        if first[0] == 7:
            chunks, send = encrypted(client)
        else:
            chunks = itertools.chain([first], chunks)
        for chunk in chunks:
            data += chunk
            while len(data) >= 7:
                packet, data = data[:7], data[7:]
                if packet[0] == 8:  # HELLO: reply with the PC name
                    send(b"N\x07DEMO-PC")
                if packet[0]:
                    print(packet.hex(), flush=True)
    except ConnectionError:
        pass


while True:
    threading.Thread(target=serve, args=(server.accept()[0],), daemon=True).start()
