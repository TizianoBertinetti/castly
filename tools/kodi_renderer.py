"""
kodi_renderer.py — deja Kodi listo como "TV" DLNA para probar Castly contra un receptor real
e independiente (la TV virtual la escribimos nosotros y comparte nuestras suposiciones).

Hace lo mismo que Ajustes > Servicios > UPnP/DLNA > "Activar UPnP" + "Permitir control remoto
por UPnP", abre Kodi y muestra su URL de descripción.

Uso (con Kodi cerrado):
    python tools/kodi_renderer.py

Después, desde el celular Kodi aparece en "Enviar al TV", y desde la PC:
    CASTLY_RENDERER=<url> ./gradlew :app:testDebugUnitTest --tests "*RendererLabTest*"
"""
from __future__ import annotations

import os
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
from find_renderers import find_renderers  # noqa: E402

KODI_CANDIDATES = [Path(r"C:\Program Files\Kodi\kodi.exe"), Path(r"C:\Program Files (x86)\Kodi\kodi.exe")]
SETTINGS = Path(os.environ.get("APPDATA", "")) / "Kodi" / "userdata" / "guisettings.xml"
WANTED = {"services.upnp": "true", "services.upnprenderer": "true"}


def kodi_running() -> bool:
    out = subprocess.run(["tasklist", "/FI", "IMAGENAME eq kodi.exe"], capture_output=True, text=True).stdout
    return "kodi.exe" in out.lower()


def enable_upnp() -> None:
    if SETTINGS.exists():
        shutil.copy2(SETTINGS, SETTINGS.with_suffix(".xml.castly-bak"))
        tree = ET.parse(SETTINGS)
        root = tree.getroot()
    else:
        # Kodi nunca se abrió: alcanza con estas dos; el resto lo completa Kodi con sus valores por defecto
        SETTINGS.parent.mkdir(parents=True, exist_ok=True)
        root = ET.Element("settings", {"version": "2"})
        tree = ET.ElementTree(root)
    for key, value in WANTED.items():
        node = root.find(f"setting[@id='{key}']")
        if node is None:
            node = ET.SubElement(root, "setting", {"id": key})
        node.attrib.pop("default", None)  # "default" hace que Kodi ignore el valor guardado
        node.text = value
    tree.write(SETTINGS, encoding="utf-8", xml_declaration=False)
    print(f"[kodi] UPnP y control remoto por UPnP activados en {SETTINGS}")


def main() -> None:
    kodi = next((p for p in KODI_CANDIDATES if p.exists()), None)
    if kodi is None:
        sys.exit("[kodi] Kodi no está instalado. Instalalo con:\n    winget install --id XBMCFoundation.Kodi -e")
    if kodi_running():
        sys.exit("[kodi] Cerrá Kodi primero: al salir guarda su configuración y pisaría el cambio.")
    enable_upnp()
    subprocess.Popen([str(kodi)])
    print("[kodi] Abriendo Kodi, espero a que anuncie el renderer...")
    for _ in range(12):
        time.sleep(5)
        kodis = [d for d in find_renderers() if "kodi" in (d.get("manufacturer", "") + d["name"]).lower()]
        if kodis:
            for d in kodis:
                print(f"[kodi] Listo: {d['name']}\n    {d['location']}")
            print("\nPrueba desde la PC (PowerShell):")
            print(f'    $env:CASTLY_RENDERER = "{kodis[0]["location"]}"')
            print('    ./gradlew :app:testDebugUnitTest --tests "*RendererLabTest*"')
            return
    print("[kodi] Kodi no apareció en la red. Revisá en Ajustes > Servicios > UPnP/DLNA que estén activados "
          "'Activar UPnP' y 'Permitir control remoto por UPnP', y que el firewall de Windows deje pasar a Kodi.")


if __name__ == "__main__":
    main()
