"""Check D-pad focus and visible settings on the installed Android TV receiver."""
from pathlib import Path
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.tvplayair.receiver"


def shell(*args, timeout=20):
    return subprocess.check_output(["adb", "shell", *args], text=True, timeout=timeout)


def press(key):
    shell("input", "keyevent", "KEYCODE_" + key)
    time.sleep(0.35)


def screen(name):
    sdk = int(shell("getprop", "ro.build.version.sdk").strip() or "0")
    target = Path(name + ".png")
    if sdk < 26:
        remote = f"/data/local/tmp/{name}.png"
        shell("screencap", "-p", remote)
        subprocess.run(["adb", "pull", remote, str(target)], check=True, stdout=subprocess.DEVNULL, timeout=20)
    else:
        target.write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"], timeout=20))


def expect_focus(label, value=None):
    focused = []
    for _ in range(6):
        focused = []
        try:
            shell("rm", "-f", "/sdcard/menu.xml")
            shell("uiautomator", "dump", "/sdcard/menu.xml")
            root = ET.fromstring(shell("cat", "/sdcard/menu.xml"))
        except (subprocess.SubprocessError, ET.ParseError):
            time.sleep(0.5)
            continue
        for node in root.iter("node"):
            if node.get("focused") != "true":
                continue
            texts = " ".join(child.get("text", "") + " " + child.get("content-desc", "") for child in node.iter())
            focused.append(texts)
            if label in texts and (value is None or any(child.get("text") == value for child in node.iter())):
                print("OK", texts.strip(), flush=True)
                return
        time.sleep(0.4)
    try:
        screen("menu-failure")
    except subprocess.SubprocessError:
        pass
    raise AssertionError(f"Expected {label} {value or ''}, focused {focused}")


def main():
    # Previous background checks may have left another activity in front.
    shell("am", "force-stop", PACKAGE)
    shell("appops", "set", PACKAGE, "SYSTEM_ALERT_WINDOW", "allow")
    shell("dumpsys", "deviceidle", "whitelist", "+" + PACKAGE)
    shell("am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
    time.sleep(4)
    expect_focus("Ajustes")
    screen("home")
    press("DPAD_LEFT")
    expect_focus("Abrir al recibir")
    press("MENU")
    expect_focus("Nombre en AirPlay")
    screen("settings")
    press("BACK")
    expect_focus("Abrir al recibir")
    press("DPAD_RIGHT")
    press("DPAD_CENTER")
    expect_focus("Nombre en AirPlay")
    for label in ["Iniciar con el televisor", "Mantener activo", "Abrir al recibir", "Notificaciones",
                  "Resolución máxima", "Códec de vídeo", "Desfase de audio"]:
        press("DPAD_DOWN")
        expect_focus(label)
    press("DPAD_RIGHT")
    expect_focus("Desfase de audio", "10 ms")
    screen("offset")
    press("DPAD_CENTER")
    expect_focus("Desfase de audio", "0 ms")
    press("DPAD_DOWN")
    press("DPAD_DOWN")
    expect_focus("Red")
    screen("diagnostics")
    press("BACK")
    expect_focus("Ajustes")


if __name__ == "__main__":
    main()
