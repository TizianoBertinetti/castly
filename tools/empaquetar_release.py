"""Arma el paquete de una release en dist/: APK, licencias, notas y SHA-256.

Uso:  python tools/empaquetar_release.py [--tag v1.0.0] [--sin-compilar]

La versión sale de app/build.gradle.kts (única fuente). La firma la resuelve Gradle
(variables CASTLY_* o keystore.properties); sin esos datos el APK sale sin firmar.
"""

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LICENSE_ASSETS = (
    "assets/licencias/LICENSE.txt",
    "assets/licencias/NOTICE.txt",
    "assets/licencias/Apache-2.0.txt",
    "assets/licencias/MIT-mpegts.txt",
    "assets/licencias/MPL-2.0.txt",
)


def version_name(gradle_text: str) -> str:
    match = re.search(r'^\s*versionName\s*=\s*"([^"]+)"', gradle_text, re.MULTILINE)
    if not match:
        raise SystemExit("No encontré versionName en app/build.gradle.kts")
    return match.group(1)


def check_tag(tag: str, version: str) -> None:
    if tag != f"v{version}":
        raise SystemExit(f"El tag {tag} no coincide con versionName {version} (se esperaba v{version})")


def changelog_section(changelog: str, version: str) -> str:
    match = re.search(
        rf"^## \[?{re.escape(version)}\]?[^\n]*\n(.*?)(?=^## |\Z)", changelog, re.MULTILINE | re.DOTALL
    )
    if not match or not match.group(1).strip():
        raise SystemExit(f"CHANGELOG.md no tiene una sección para la versión {version}")
    return match.group(1).strip()


def release_notes(version: str, signed: bool, changes: str) -> str:
    if signed:
        warning = (
            "El APK no viene de una tienda: Android va a pedir que permitas instalar apps de origen "
            "desconocido. Los pasos están en el README."
        )
    else:
        warning = (
            "**ATENCIÓN: este APK está SIN FIRMAR y Android no lo instala.** No publicar esta release "
            "hasta reemplazarlo por uno firmado."
        )
    return f"# Castly {version}\n\n{warning}\n\n{changes}\n"


def find_apk(output_dir: Path) -> tuple[Path, bool]:
    """Devuelve (apk, firmado). Si quedaron los dos de compilaciones distintas, vale el más nuevo."""
    candidates = [
        (output_dir / name, signed)
        for name, signed in (("app-release.apk", True), ("app-release-unsigned.apk", False))
        if (output_dir / name).is_file()
    ]
    if not candidates:
        raise SystemExit(f"No hay APK release en {output_dir}")
    return max(candidates, key=lambda c: c[0].stat().st_mtime)


def missing_licenses(apk: Path) -> list[str]:
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
    return [name for name in LICENSE_ASSETS if name not in names]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def package(root: Path, tag: str | None = None) -> list[Path]:
    version = version_name((root / "app" / "build.gradle.kts").read_text(encoding="utf-8"))
    if tag:
        check_tag(tag, version)
    changes = changelog_section((root / "CHANGELOG.md").read_text(encoding="utf-8"), version)
    apk, signed = find_apk(root / "app" / "build" / "outputs" / "apk" / "release")
    missing = missing_licenses(apk)
    if missing:
        raise SystemExit(f"El APK no trae las licencias: {', '.join(missing)}")

    dist = root / "dist"
    dist.mkdir(exist_ok=True)
    for old in dist.glob("castly-*.apk"):
        old.unlink()
    target = dist / (f"castly-{version}.apk" if signed else f"castly-{version}-sin-firmar.apk")
    shutil.copyfile(apk, target)
    files = [target]
    for name, copy_as in (("LICENSE", "LICENSE.txt"), ("NOTICE", "NOTICE.txt")):
        shutil.copyfile(root / name, dist / copy_as)
        files.append(dist / copy_as)
    (dist / "SHA256SUMS.txt").write_text(
        "".join(f"{sha256(f)}  {f.name}\n" for f in files), encoding="utf-8", newline="\n"
    )
    (dist / "NOTAS.md").write_text(release_notes(version, signed, changes), encoding="utf-8", newline="\n")
    if not signed:
        print("AVISO: el APK está SIN FIRMAR (faltan los datos de firma). Android no lo instala.")
    for f in files:
        print(f"{sha256(f)}  {f.relative_to(root)}  ({f.stat().st_size} bytes)")
    return files


def build(root: Path) -> None:
    gradlew = root / ("gradlew.bat" if os.name == "nt" else "gradlew")
    subprocess.run([str(gradlew), ":app:assembleRelease"], cwd=root, check=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--tag", help="tag de git que se está publicando; tiene que ser v<versionName>")
    parser.add_argument("--sin-compilar", action="store_true", help="usa el APK release ya compilado")
    args = parser.parse_args()
    if args.tag:
        check_tag(args.tag, version_name((ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")))
    if not args.sin_compilar:
        build(ROOT)
    package(ROOT, args.tag)
    return 0


if __name__ == "__main__":
    sys.exit(main())
