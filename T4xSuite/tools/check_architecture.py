"""Check maintained file coverage and APK version; semantic documentation still needs review."""

from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
doc_path = ROOT / "architecture.md"
if not doc_path.is_file():
    sys.exit("Missing architecture.md; update documentation with every feature or fix.")
doc = doc_path.read_text()
catalog = set(re.findall(r"`([^`\n]+)`", doc))
files = [ROOT / name for name in (
    "AndroidManifest.xml", "build.sh", "README.md", "PLAN.md", "AGENTS.md", ".gitignore",
)]
for directory in ("src", "res", "tests", "tools", "assets"):
    files += [p for p in (ROOT / directory).rglob("*") if p.is_file() and "__pycache__" not in p.parts]
files += [ROOT / "rust/t4x_core" / name for name in ("Cargo.toml", "Cargo.lock", ".cargo/config.toml")]
files += list((ROOT / "rust/t4x_core/src").rglob("*.rs"))
missing = sorted(p.relative_to(ROOT).as_posix() for p in files if p.relative_to(ROOT).as_posix() not in catalog)
if missing:
    sys.exit("Document these files in architecture.md:\n" + "\n".join(missing))
manifest = ET.parse(ROOT / "AndroidManifest.xml").getroot()
version = manifest.attrib["{http://schemas.android.com/apk/res/android}versionName"]
if f"<!-- apk-version: {version} -->" not in doc:
    sys.exit("Update architecture.md's APK version marker to match AndroidManifest.xml.")
print(f"PASS architecture catalog ({len(files)} files) and APK version {version}")
