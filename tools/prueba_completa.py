"""Corre las pruebas que necesitan un Android de verdad: conversión de video y el recorrido completo
(abrir una página, detectar el video, mandarlo a una TV de prueba y ver que lo reciba).

Uso: python tools/prueba_completa.py [--serie emulator-5554] [--sin-compilar]

Solo en un emulador con imagen «Google APIs» (no «Play Store»), porque hay que agregarle una
dirección de red. Se borra sola al apagarlo.
"""
from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

RAIZ = Path(__file__).resolve().parent.parent
APKS = RAIZ / "app" / "build" / "outputs" / "apk"
PAQUETE = "com.personal.castly.publica.debug"
DIRECCION = "198.51.100.7/32"


def buscar_adb() -> str:
    for base in (os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"), Path.home() / "AppData/Local/Android/Sdk"):
        for nombre in ("adb.exe", "adb"):
            if base and (Path(base) / "platform-tools" / nombre).is_file():
                return str(Path(base) / "platform-tools" / nombre)
    encontrado = shutil.which("adb")
    if not encontrado:
        sys.exit("No encuentro adb: instalá las platform-tools de Android.")
    return encontrado


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--serie", default="emulator-5554")
    parser.add_argument("--sin-compilar", action="store_true")
    args = parser.parse_args()
    if not args.serie.startswith("emulator-"):
        sys.exit("Esta prueba es solo para un emulador: borra los ajustes de la app de prueba.")

    if not args.sin_compilar:
        gradlew = RAIZ / ("gradlew.bat" if os.name == "nt" else "gradlew")
        subprocess.run([str(gradlew), ":app:assembleDebug", ":app:assembleDebugAndroidTest", "-q"], cwd=RAIZ, check=True)

    adb = [buscar_adb(), "-s", args.serie]
    subprocess.run([*adb, "root"], check=True, capture_output=True)
    subprocess.run([*adb, "wait-for-device"], check=True, timeout=60)
    subprocess.run([*adb, "shell", "ip", "addr", "add", DIRECCION, "dev", "lo"], capture_output=True)
    # Se mira el estado y no el código del add: falla también si la dirección ya estaba
    lo = subprocess.run([*adb, "shell", "ip", "addr", "show", "dev", "lo"], capture_output=True, text=True, check=True).stdout
    if DIRECCION not in lo:
        sys.exit(f"No pude agregar {DIRECCION} al emulador: usá una imagen «Google APIs», no «Play Store».")
    for apk in (APKS / "debug" / "app-debug.apk", APKS / "androidTest" / "debug" / "app-debug-androidTest.apk"):
        subprocess.run([*adb, "install", "-r", "-t", str(apk)], check=True, capture_output=True)
    resultado = subprocess.run(
        [*adb, "shell", "am", "instrument", "-w", f"{PAQUETE}.test/androidx.test.runner.AndroidJUnitRunner"],
        capture_output=True, text=True, encoding="utf-8", errors="replace",
    ).stdout
    print(resultado.strip())
    # «am instrument» sale siempre con 0: el resultado está en el texto
    return 0 if "\nOK (" in resultado else 1


if __name__ == "__main__":
    sys.exit(main())
