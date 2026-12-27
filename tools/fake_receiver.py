"""Stands in for the Windows receiver in CI: accepts the app and logs its packets."""
import socket
import threading

server = socket.socket()
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
server.bind(("127.0.0.1", 5000))
server.listen()


def serve(client):
    data = b""
    while chunk := client.recv(256):
        data += chunk
        while len(data) >= 7:
            packet, data = data[:7], data[7:]
            if packet[0] == 8:  # HELLO: reply with the PC name
                client.sendall(b"N\x07DEMO-PC")
            if packet[0]:
                print(packet.hex(), flush=True)


while True:
    threading.Thread(target=serve, args=(server.accept()[0],), daemon=True).start()
