"""Installs the real receiver as a service on Windows, logs in like a paired phone and checks it."""
import hashlib
import hmac
import os
import shutil
import socket
import subprocess
import time

from cryptography.hazmat.primitives.ciphers.aead import AESGCM


def run(*args, check=True):
    # A module path inherited from PowerShell 7 stops Windows PowerShell loading its own modules.
    env = {k: v for k, v in os.environ.items() if k.upper() != "PSMODULEPATH"}
    done = subprocess.run(args, capture_output=True, text=True, env=env)
    print(">", " ".join(args), "\n" + done.stdout + done.stderr, flush=True)
    if check and done.returncode:
        raise SystemExit("failed: " + args[0])
    return done.stdout


def powershell(command):
    return run("powershell", "-NoProfile", "-Command", command)


def exactly(client, count):
    data = b""
    while len(data) < count:
        chunk = client.recv(count - len(data))
        if not chunk:
            raise ConnectionError("closed by the receiver")
        data += chunk
    return data


def connect():
    for _ in range(30):
        try:
            return socket.create_connection(("127.0.0.1", 5000), timeout=5)
        except OSError:
            time.sleep(1)
    raise SystemExit("the service never started listening")


folder = os.path.join(os.environ["ProgramFiles"], "Bridge")
os.makedirs(folder, exist_ok=True)
exe = shutil.copy("Bridge-Receiver.exe", folder)
run("sc", "create", "Bridge", "binPath=", f'"{exe}" --service', "start=", "auto")
run("sc", "start", "Bridge")
try:
    # A stranger on this PC gets nothing without pairing.
    with connect() as client:
        client.sendall(bytes([8, 0, 0, 0, 0, 0, 0]))
        assert client.recv(16) == b"", "unpaired connection was answered"

    device, secret, nonce = os.urandom(16), os.urandom(32), os.urandom(16)
    run("reg", "add", r"HKLM\SOFTWARE\Bridge\Devices", "/v", device.hex(), "/t", "REG_BINARY", "/d", secret.hex(), "/f")
    with connect() as client:
        client.sendall(bytes([7, 3, 0, 0, 0, 0, 0]) + device + nonce)
        assert exactly(client, 1) == b"P"
        server = exactly(client, 16)
        seal, unseal = (AESGCM(hmac.new(secret, label + nonce + server, hashlib.sha256).digest())
                        for label in (b"bridge c2s", b"bridge s2c"))

        def send(counter, data):
            sealed = seal.encrypt(counter.to_bytes(12, "big"), data, None)
            client.sendall(len(sealed).to_bytes(2, "big") + sealed)

        def receive(counter):
            sealed = exactly(client, int.from_bytes(exactly(client, 2), "big"))
            return unseal.decrypt(counter.to_bytes(12, "big"), sealed, None)

        send(0, bytes(7))
        assert receive(0) == b"K"
        send(1, bytes([8, 0, 0, 0, 0, 0, 0]))
        name = receive(1)
        assert name[:1] == b"N" and len(name) > 2, name
        send(2, bytes([1, 0, 5, 0, 5, 0, 0]))  # move the pointer

    powershell("Get-CimInstance Win32_Process -Filter \"Name='Bridge-Receiver.exe'\" | ForEach-Object { "
               "$o = Invoke-CimMethod -InputObject $_ -MethodName GetOwner; "
               "'{0} session={1} user={2} MB={3:N1} {4}' -f $_.ProcessId, $_.SessionId, $o.User, "
               "($_.WorkingSetSize/1MB), $_.CommandLine }")
    owner = powershell("(Get-CimInstance Win32_Process -Filter \"Name='Bridge-Receiver.exe'\" | "
                       "Where-Object CommandLine -like '*--agent*' | Invoke-CimMethod -MethodName GetOwner).User")
    assert owner.strip() == "SYSTEM", owner
    access = powershell("(Get-Acl HKLM:\\SOFTWARE\\Bridge).Access.IdentityReference.Value")
    assert "Users" not in access, access
    run("sc", "stop", "Bridge")
    time.sleep(8)
    assert "Bridge-Receiver" not in run("tasklist"), "still running after stop"
    print("Smoke test passed")
finally:
    run("sc", "stop", "Bridge", check=False)
    run("sc", "delete", "Bridge", check=False)
