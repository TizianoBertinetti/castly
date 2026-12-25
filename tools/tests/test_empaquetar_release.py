import os
import tempfile
import unittest
import zipfile
from pathlib import Path

from tools import empaquetar_release as pkg


def fake_project(root: Path, apk_name: str, assets=pkg.LICENSE_ASSETS) -> None:
    out = root / "app" / "build" / "outputs" / "apk" / "release"
    out.mkdir(parents=True)
    (root / "app" / "build.gradle.kts").write_text('  versionName = "1.2.3"\n', encoding="utf-8")
    (root / "CHANGELOG.md").write_text("# Cambios\n\n## 1.2.3\n\n- Algo nuevo.\n\n## 1.2.2\n\n- Viejo.\n", encoding="utf-8")
    (root / "LICENSE").write_text("MIT", encoding="utf-8")
    (root / "NOTICE").write_text("avisos", encoding="utf-8")
    with zipfile.ZipFile(out / apk_name, "w") as archive:
        for name in assets:
            archive.writestr(name, "x")


class EmpaquetarReleaseTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def test_sin_firma_lo_dice_en_el_nombre_y_en_las_notas(self):
        fake_project(self.root, "app-release-unsigned.apk")
        files = pkg.package(self.root, "v1.2.3")
        self.assertEqual(files[0].name, "castly-1.2.3-sin-firmar.apk")
        notes = (self.root / "dist" / "NOTAS.md").read_text(encoding="utf-8")
        self.assertIn("SIN FIRMAR", notes)
        self.assertIn("Algo nuevo", notes)
        self.assertNotIn("Viejo", notes)
        sums = (self.root / "dist" / "SHA256SUMS.txt").read_text(encoding="utf-8")
        self.assertIn(f"{pkg.sha256(files[0])}  castly-1.2.3-sin-firmar.apk\n", sums)

    def test_firmado(self):
        fake_project(self.root, "app-release.apk")
        files = pkg.package(self.root)
        self.assertEqual(files[0].name, "castly-1.2.3.apk")
        self.assertNotIn("SIN FIRMAR", (self.root / "dist" / "NOTAS.md").read_text(encoding="utf-8"))

    def test_con_los_dos_apk_vale_el_mas_nuevo(self):
        signed, unsigned = self.root / "app-release.apk", self.root / "app-release-unsigned.apk"
        for apk in (signed, unsigned):
            apk.write_bytes(b"x")
        for old, new in ((signed, unsigned), (unsigned, signed)):
            os.utime(old, (1000, 1000))
            os.utime(new, (2000, 2000))
            self.assertEqual(pkg.find_apk(self.root), (new, new == signed))

    def test_rechaza_tag_distinto_de_la_version(self):
        fake_project(self.root, "app-release.apk")
        with self.assertRaises(SystemExit):
            pkg.package(self.root, "v9.0.0")

    def test_rechaza_apk_sin_licencias(self):
        fake_project(self.root, "app-release.apk", assets=("assets/licencias/LICENSE.txt",))
        with self.assertRaises(SystemExit):
            pkg.package(self.root)

    def test_rechaza_changelog_sin_la_version(self):
        with self.assertRaises(SystemExit):
            pkg.changelog_section("## 1.0.0\n\n- x\n", "2.0.0")


if __name__ == "__main__":
    unittest.main()
