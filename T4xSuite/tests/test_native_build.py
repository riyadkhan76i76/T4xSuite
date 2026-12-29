"""Exercise real APK packaging at ZIP padding boundaries, without Android tools."""

from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile

ROOT = Path(__file__).resolve().parents[1]


class NativePackagingTests(unittest.TestCase):
    def test_verifier_rejects_missing_compressed_or_misaligned_native_payload(self):
        with tempfile.TemporaryDirectory(dir=ROOT / "build", prefix="native-verify-") as directory:
            apk_path = Path(directory) / "fixture.apk"
            for mode in (None, ZIP_STORED, ZIP_DEFLATED):
                with ZipFile(apk_path, "w") as apk:
                    if mode is not None:
                        apk.writestr("lib/arm64-v8a/libt4x_core.so", b"ELF fixture", compress_type=mode)
                result = subprocess.run(
                    ["python3", str(ROOT / "tools/package_apk.py"), "--verify", str(apk_path)],
                    capture_output=True, text=True, timeout=10)
                self.assertNotEqual(result.returncode, 0, result.stdout)

    def test_native_payload_padding_including_short_extra_fields(self):
        with tempfile.TemporaryDirectory(dir=ROOT / "build", prefix="native-package-") as directory:
            base = Path(directory)
            native = base / "build/staging/lib/arm64-v8a/libt4x_core.so"
            native.parent.mkdir(parents=True)
            native.write_bytes(b"ELF fixture\0" * 32)
            # No DEX entries makes the native header start exactly controllable.
            with ZipFile(base / "dex.zip", "w"):
                pass
            name = "lib/arm64-v8a/libt4x_core.so"
            for remainder in (0, 1, 2, 3, 4, 8192, 16383):
                # "fixture" needs seven bytes of ZIP extra padding (3 + header).
                overhead = 44 + 30 + len(name)
                size = (16384 - remainder - overhead) % 16384
                with ZipFile(base / "resources.apk", "w") as resources:
                    resources.writestr("fixture", bytes(size), compress_type=ZIP_STORED)
                result = subprocess.run(
                    ["python3", str(ROOT / "tools/package_apk.py"), "resources.apk", "dex.zip", "output.apk"],
                    cwd=base, capture_output=True, text=True, timeout=10)
                self.assertEqual(result.returncode, 0, result.stderr)
                with ZipFile(base / "output.apk") as apk, (base / "output.apk").open("rb") as raw:
                    info = apk.getinfo(name)
                    self.assertEqual(info.compress_type, ZIP_STORED)
                    raw.seek(info.header_offset + 26)
                    name_size, extra_size = struct.unpack("<HH", raw.read(4))
                    self.assertEqual((info.header_offset + 30 + name_size + extra_size) % 16384, 0)
                    if info.extra:
                        field_id, payload_size = struct.unpack("<HH", info.extra[:4])
                        self.assertEqual(field_id, 0xD935)
                        self.assertEqual(payload_size + 4, len(info.extra))
                    self.assertEqual(apk.read(name), native.read_bytes())


if __name__ == "__main__":
    unittest.main(verbosity=2)
