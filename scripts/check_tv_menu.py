"""Check D-pad focus and visible settings on the installed Android TV receiver."""
from pathlib import Path
import subprocess
import time
import xml.etree.ElementTree as ET

PACKAGE = "com.tvplayair.receiver"


def shell(*args):
    return subprocess.check_output(["adb", "shell", *args], text=True)


def press(key):
    shell("input", "keyevent", "KEYCODE_" + key)
    time.sleep(0.35)


def screen(name):
    Path(name + ".png").write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"]))


def expect_focus(label, value=None):
    shell("uiautomator", "dump", "/sdcard/menu.xml")
    root = ET.fromstring(shell("cat", "/sdcard/menu.xml"))
    focused = []
    for node in root.iter("node"):
        if node.get("focused") != "true":
            continue
        texts = " ".join(child.get("text", "") + " " + child.get("content-desc", "") for child in node.iter())
        focused.append(texts)
        if label in texts and (value is None or any(child.get("text") == value for child in node.iter())):
            print("OK", texts.strip(), flush=True)
            return
    screen("menu-failure")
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
