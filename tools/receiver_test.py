"""Drives the release receiver APK on an emulator: first with the real controller app, then raw packets."""
import hashlib, hmac, os, re, socket, struct, subprocess, sys, time, glob

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

os.makedirs("shots", exist_ok=True)
api = sys.argv[1]
failed = []


def adb(*a, binary=False):
    return subprocess.run(["adb", *a], capture_output=True, text=not binary, timeout=120).stdout


def shell(c):
    return adb("shell", c)


def shot(name):
    time.sleep(2)
    open(f"shots/{name}.png", "wb").write(adb("exec-out", "screencap", "-p", binary=True))


def check(name, ok, extra=""):
    print(f"::notice::api{api} {name}: {'PASS' if ok else 'FAIL'} {extra}", flush=True)
    if not ok:
        failed.append(name)


def read_code():
    """The code on the receiver's screen. uiautomator restarts accessibility services, so wait after."""
    shell("am start -W -n com.simbuild.bridgereceiver/.ReceiverActivity")
    time.sleep(3)
    for _ in range(5):
        shell("uiautomator dump /sdcard/ui.xml")
        found = re.search(r'content-desc="Code (\d{4})"', shell("cat /sdcard/ui.xml"))
        open("shots/ui.xml", "w").write(shell("cat /sdcard/ui.xml"))
        if not found:
            print("::notice::ui " + " | ".join(re.findall(r'(?:text|content-desc)="([^"]+)"', shell("cat /sdcard/ui.xml")))[:600], flush=True)
        time.sleep(6)
        if found:
            return found.group(1)
    return None


def top():
    return "".join(re.findall(r"(?:mResumedActivity|topResumedActivity|ResumedActivity).*? (\S+/\S+)", shell("dumpsys activity activities"))[:1])


# Release builds are unsigned: sign them the way the release workflow does.
subprocess.run("keytool -genkeypair -keystore /tmp/t.jks -storepass android -keypass android -alias t "
               "-keyalg RSA -keysize 2048 -dname CN=t -validity 30", shell=True, check=True)
signer = sorted(glob.glob(os.environ["ANDROID_HOME"] + "/build-tools/*/apksigner"))[-1]
for module in ("app", "android-receiver"):
    src = glob.glob(f"{module}/build/outputs/apk/release/*.apk")[0]
    subprocess.run([signer, "sign", "--ks", "/tmp/t.jks", "--ks-pass", "pass:android", "--out", f"/tmp/{module}.apk", src], check=True)
    print(adb("install", f"/tmp/{module}.apk"))

shell("settings put secure immersive_mode_confirmations confirmed")
shell("am start -W -n com.simbuild.bridgereceiver/.ReceiverActivity")
shot("receiver-off")
shell("settings put secure enabled_accessibility_services com.simbuild.bridgereceiver/com.simbuild.bridgereceiver.ReceiverService")
shell("settings put secure accessibility_enabled 1")
time.sleep(5)
shell("input keyevent KEYCODE_HOME")
shell("am start -W -n com.simbuild.bridgereceiver/.ReceiverActivity")
shot("receiver-on")
adb("logcat", "-c")

code = read_code()
check("receiver shows a code", code is not None)
shot("receiver-code")
# The real phone app, in USB mode, reaches 127.0.0.1:5000 = the receiver on the same emulator.
shell("am start -W -n com.simbuild.mousebridge/.MainActivity")
time.sleep(5)
shot("phone-code-screen")
shell(f"input text {code}")
time.sleep(8)
shot("controller-connected")
shell("am force-stop com.simbuild.mousebridge")

adb("forward", "tcp:15000", "tcp:5000")
device = os.urandom(16)


def exactly(s, n):
    data = b""
    while len(data) < n:
        c = s.recv(n - len(data))
        if not c:
            raise ConnectionError("closed")
        data += c
    return data


def pair(code):
    global secret
    key = ec.generate_private_key(ec.SECP256R1())
    public = key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    p = socket.create_connection(("127.0.0.1", 15000), 30)
    p.sendall(bytes([7, 5, 0, 0, 0, 0, 0]) + device + public + b"\x02ci")
    verdict = exactly(p, 1)
    if verdict == b"Y":
        other = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), exactly(p, 65))
        shared = hashlib.sha256(b"bridge pair" + key.exchange(ec.ECDH(), other) + device).digest()
        p.sendall(hmac.new(shared, b"bridge code" + code.encode(), hashlib.sha256).digest())
        verdict = exactly(p, 1)
        if verdict == b"K":
            secret = shared
    p.close()
    return verdict


code = read_code()
wrong = "%04d" % ((int(code) + 1) % 10000)
check("wrong code refused", pair(wrong) == b"W")
check("right code pairs", pair(code) == b"K")

s = socket.create_connection(("127.0.0.1", 15000), 20)
mine = os.urandom(16)
s.sendall(bytes([7, 3, 0, 0, 0, 0, 0]) + device + mine)
assert exactly(s, 1) == b"P"
theirs = exactly(s, 16)
seal, opener = (AESGCM(hmac.new(secret, l + mine + theirs, hashlib.sha256).digest()) for l in (b"bridge c2s", b"bridge s2c"))
sent = got = 0


def send(kind, buttons=0, dx=0, dy=0, wheel=0):
    global sent
    sealed = seal.encrypt(sent.to_bytes(12, "big"), struct.pack("<BBhhb", kind, buttons, dx, dy, wheel), None)
    sent += 1
    s.sendall(len(sealed).to_bytes(2, "big") + sealed)
    time.sleep(0.05)


def receive():
    global got
    data = opener.decrypt(got.to_bytes(12, "big"), exactly(s, int.from_bytes(exactly(s, 2), "big")), None)
    got += 1
    return data


send(0)
check("encrypted login", receive() == b"K")
send(8)
reply = receive()
check("name reply", reply[:1] == b"N", reply[2:].decode())


def click(button=1):
    send(2, button)
    send(2, 0)
    time.sleep(2)


shell("input keyevent KEYCODE_HOME")
shell("am start -W -a android.settings.SETTINGS")
time.sleep(3)
send(1, dx=0, dy=300)
shot("pointer")
before = adb("exec-out", "screencap", "-p", binary=True)
send(3, wheel=-4)
time.sleep(3)
shot("scrolled")
check("scroll changes screen", adb("exec-out", "screencap", "-p", binary=True) != before)
send(3, wheel=8)
time.sleep(2)

shell("am start -W -a android.settings.APP_SEARCH_SETTINGS")
time.sleep(5)
for vk, mod in ((0x57, 2), (0x49, 0), (0x46, 0), (0x49, 0), (0x58, 0)):
    send(5, dx=vk, dy=mod)
    time.sleep(0.5)
send(5, dx=0x08)
time.sleep(2)
shot("typed")
print("::notice::api%s typed screen: %s" % (api, top()))

click(4)
check("middle click goes home", "settings" not in top().lower(), top())
shell("am start -W -n com.simbuild.bridgereceiver/.ReceiverActivity")
time.sleep(2)
click(2)
time.sleep(1)
check("right click goes back", "bridgereceiver" not in top(), top())

# Left tap: pointer to the top-left, then onto the receiver's first button.
shell("am start -W -n com.simbuild.bridgereceiver/.ReceiverActivity")
time.sleep(2)
size = re.findall(r"(\d+)x(\d+)", shell("wm size"))[-1]
for _ in range(4):
    send(1, dx=-2000, dy=-2000)
send(1, dx=int(size[0]) // 2, dy=int(size[1]) // 2)
shot("before-tap")
click(1)
shot("after-tap")

wrong = "%04d" % ((int(read_code()) + 1) % 10000)
for _ in range(5):
    last = pair(wrong)
check("guessing is limited", pair(wrong) == b"L")
shot("locked")

crash = [l for l in adb("logcat", "-d").splitlines() if "FATAL EXCEPTION" in l]
check("no crash", not crash)
open("shots/log.txt", "w").write(adb("logcat", "-d", "-s", "AndroidRuntime", "BridgeReceiver"))
sys.exit(1 if failed else 0)
