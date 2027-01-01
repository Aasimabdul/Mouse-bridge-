"""Stands in for the Windows receiver in CI: accepts the app and logs its packets.

Its Wi-Fi encryption is an independent implementation, so the emulator run
checks that the app really speaks the protocol in PROTOCOL.md.
"""
import hashlib
import hmac
import os
import socket
import threading

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

paired = {}  # device id -> secret


def exactly(client, count):
    data = b""
    while len(data) < count:
        chunk = client.recv(count - len(data))
        if not chunk:
            raise ConnectionError
        data += chunk
    return data


def pair(client, device):
    """Pairs like a PC showing the code 4827."""
    phone = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), exactly(client, 65))
    exactly(client, exactly(client, 1)[0])  # phone name
    private = ec.generate_private_key(ec.SECP256R1())
    shared = private.exchange(ec.ECDH(), phone)
    paired[device] = hashlib.sha256(b"bridge pair" + shared + device).digest()
    client.sendall(b"Y" + private.public_key().public_bytes(
        serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint))
    proof = exactly(client, 32)
    right = hmac.compare_digest(proof, hmac.new(paired[device], b"bridge code4827", hashlib.sha256).digest())
    client.sendall(b"K" if right else b"W")
    if right:
        print("phone-paired", flush=True)
    else:
        del paired[device]


def encrypted(client, device):
    """Yields decrypted frames; replies 'K' after the first one."""
    client_nonce = exactly(client, 16)
    server_nonce = os.urandom(16)
    client.sendall(b"P" + server_nonce)
    opener, sealer = (
        AESGCM(hmac.new(paired[device], label + client_nonce + server_nonce, hashlib.sha256).digest())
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
    data = b""
    try:
        first = exactly(client, 7)
        if first[0] == 7:
            device = exactly(client, 16)
            if first[1] == 5:
                pair(client, device)
                return
            if device not in paired:
                exactly(client, 16)
                client.sendall(b"U")
                return
            chunks, send = encrypted(client, device)
        else:
            return  # everything must log in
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
