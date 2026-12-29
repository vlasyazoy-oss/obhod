"""Проверка пробной сборки на эмуляторе (запускает .github/workflows/android.yml). Скриншоты — в папку shots/.

    python3 scripts/emulator_check.py путь/к/app-x86_64-release.apk
"""
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

PKG = "org.obhod.app.test"
CODE = "org.obhod.app"
bad = []


def adb(*a, timeout=60):
    return subprocess.run(["adb", *a], capture_output=True, timeout=timeout).stdout


def sh(cmd, timeout=60):
    return adb("shell", cmd, timeout=timeout).decode(errors="replace")


def nodes():
    for _ in range(5):
        sh("uiautomator dump /sdcard/ui.xml")
        raw = adb("exec-out", "cat", "/sdcard/ui.xml").decode(errors="replace")
        if "<hierarchy" in raw:
            return list(ET.fromstring(raw[raw.index("<?xml"):]).iter("node"))
        time.sleep(1)
    return []


def texts():
    return [n.get("text") for n in nodes() if n.get("text")]


def tap(label, exact=True):
    for n in nodes():
        v = n.get("text") or ""
        if v == label or (not exact and label in v):
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
            sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
            time.sleep(1.5)
            return True
    print("  не нашёл на экране:", label, texts())
    return False


def shot(name):
    os.makedirs("shots", exist_ok=True)
    with open(f"shots/{name}.png", "wb") as f:
        f.write(adb("exec-out", "screencap", "-p"))


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name, detail)
    if not ok:
        bad.append(name)


def wait_text(part, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if any(part in x for x in texts()):
            return True
        time.sleep(1)
    return False


def pid(name):
    return sh(f"pidof {name}").strip()


def web():
    # sleep держит ввод открытым: иначе nc закрывается раньше, чем придёт ответ
    return "HTTP/1." in sh(r"(printf 'GET / HTTP/1.0\r\nHost: example.com\r\n\r\n'; sleep 5) | timeout 15 nc example.com 80 | head -1")


def set_prefs(**kv):
    """Настройки приложения напрямую (нужен adb root), приложение при этом закрыто."""
    sh(f"am force-stop {PKG}")
    time.sleep(1)
    body = "".join(f'<string name="{k}">{escape(v)}</string>' for k, v in kv.items())
    with open("/tmp/obhod.xml", "w", encoding="utf-8") as f:
        f.write(f"<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>{body}</map>")
    d = f"/data/data/{PKG}/shared_prefs"
    owner = sh(f"stat -c %u:%g /data/data/{PKG}").strip()
    sh(f"mkdir -p {d}")
    adb("push", "/tmp/obhod.xml", f"{d}/obhod.xml")
    sh(f"chown -R {owner} {d}; chmod 771 {d}; chmod 660 {d}/obhod.xml; restorecon -R {d}")


def tap_emblem():
    for n in nodes():
        x1, y1, x2, y2 = map(int, re.findall(r"\d+", n.get("bounds")))
        if n.get("clickable") == "true" and n.get("class") == "android.view.View" and x2 - x1 > 400:
            sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
            return True
    return False


def start_app():
    sh(f"am start -W -n {PKG}/{CODE}.MainActivity")
    time.sleep(3)


adb("root")
time.sleep(3)
print(adb("install", "-r", sys.argv[1], timeout=180).decode())
sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS; pm grant {PKG} android.permission.CAMERA; appops set {PKG} ACTIVATE_VPN allow")
sh("logcat -c")
start_app()
shot("1-home")
check("экран открылся", any("Tap the emblem" in x for x in texts()), texts())

check("сама проверка интернета работает (без VPN)", web())

tap("Routing")
shot("2-routing")
tap("Auto-pick strategy")
shot("3-autopick")
check("автоподбор закончился", wait_text("OK", 150), texts())
# Сборочная машина режет соединения с именами YouTube и Discord (см. android.yml), как это делает фильтр провайдера
check("автоподбор нашёл рабочую стратегию", any("Sites opened: 2 of 2" in x for x in texts()), texts())
shot("4-autopick-result")
tap("OK")
tap("Apps outside the VPN")
time.sleep(3)
shot("5-apps")
check("список приложений не пуст", len(texts()) > 4, texts())
sh("input keyevent BACK")
time.sleep(1)
tap("Home")

check("эмблема на месте", tap_emblem())
check("подключилось", wait_text("Connected", 25), texts())
check("TUN поднят", "172.19.0.1" in sh("ip addr"))
check("интернет через VPN", web())
time.sleep(3)
shot("6-connected")
print("  счётчики:", texts())
check("счётчик времени идёт", any(re.fullmatch(r"\d\d:\d\d:\d\d", x) for x in texts()))

reply = sh(r"printf '\005\001\000' | timeout 5 nc -w 3 127.0.0.1 2080 | od -An -tx1").split()
check("прокси без пароля не пускает", reply[:2] == ["05", "ff"], reply)

old = pid("libsingbox.so")
sh(f"kill -9 {old}")
time.sleep(7)
new = pid("libsingbox.so")
check("упавший sing-box перезапущен", bool(old) and bool(new) and new != old, f"{old} -> {new}")
check("интернет после перезапуска", web())
for _ in range(3):
    sh("kill -9 $(pidof libsingbox.so)")
    time.sleep(6)
check("после серии падений — ошибка, а не «подключено»", wait_text("keeps stopping", 10), texts())
shot("7-error")
check("сеть не осталась заблокированной", web() and "172.19.0.1" not in sh("ip addr"))

sh(f"cmd statusbar add-tile {PKG}/{CODE}.ObhodTile")
time.sleep(2)
sh(f"cmd statusbar click-tile {PKG}/{CODE}.ObhodTile")
time.sleep(8)
check("плитка включает VPN", "172.19.0.1" in sh("ip addr"))
sh("cmd statusbar expand-settings")
time.sleep(2)
shot("8-tile")
sh(f"cmd statusbar click-tile {PKG}/{CODE}.ObhodTile")
time.sleep(5)
check("плитка выключает VPN", "172.19.0.1" not in sh("ip addr"))
sh("cmd statusbar collapse")

start_app()
tap("QR")
time.sleep(4)
shot("9-scan")
check("сканер открылся", any("Point the camera" in x for x in texts()), texts())
# Ключи: подписка из репозитория, на сборочной машине отвечает настоящий сервер Shadowsocks
sub = os.environ["SUB_URL"]
old_key = {"name": "Old", "uri": "ss://old", "sub": sub,
           "outbound": {"type": "shadowsocks", "server": "10.0.2.2", "server_port": 1, "method": "aes-256-gcm", "password": "x"}}
set_prefs(lang="en", mode="vpn", keys=json.dumps([old_key]))
start_app()
tap("Refresh")
check("подписка обновилась", wait_text("keys: 2", 30), texts())
tap("Test")
check("рабочий ключ показал задержку", wait_text(" ms", 40), texts())
time.sleep(14)
shot("10-keys")
tap("Good")
shot("11-key-list")
listed = texts()
check("мёртвый ключ помечен", any("Dead" in x and "no reply" in x for x in listed), listed)
sh("input keyevent BACK")
time.sleep(1)
tap("Paste key")
print("  вставка из буфера:", texts()[-6:])
tap_emblem()
check("VPN по ключу подключился", wait_text("Connected", 25), texts())
check("интернет через ключ", web())
with open("/tmp/ss.log", encoding="utf-8", errors="replace") as f:
    served = [x for x in f if "inbound connection to" in x and ":80" in x]
check("трафик дошёл до сервера ключа", any("example.com" in x or "cp.cloudflare" not in x for x in served), served[-3:])
shot("12-vpn-key")
tap_emblem()
time.sleep(4)
check("эмблема выключает VPN", "172.19.0.1" not in sh("ip addr"))

# Плитка после принудительной остановки приложения: как у пользователя — открыть шторку и нажать
sh(f"am force-stop {PKG}")
time.sleep(2)
sh("cmd statusbar expand-settings")
time.sleep(4)
sh(f"cmd statusbar click-tile {PKG}/{CODE}.ObhodTile")
time.sleep(9)
up = "172.19.0.1" in sh("ip addr")
check("плитка работает после остановки приложения", up,
      "" if up else sh("logcat -d | grep -iE 'obhod|TileService|TileLifecycle' | tail -25"))
crash = [x for x in sh("logcat -d -b crash").splitlines() if x.strip()]
check("без сбоев", not any(PKG in x for x in crash), "\n".join(crash[-30:]))
print("НЕ ПРОШЛО:" if bad else "ВСЁ ПРОШЛО", bad)
sys.exit(1 if bad else 0)
