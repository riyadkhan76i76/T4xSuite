"""Combine AAPT2 and D8 output; align stored ZIP entries before APK signing."""

import copy
import struct
import sys
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile, ZipInfo


def align(item, apk, boundary):
    start = apk.fp.tell() + 30 + len(item.filename.encode("utf-8"))
    padding = -start % boundary
    if padding:
        # A ZIP extra field includes its four-byte header in the padding.
        if padding < 4:
            padding += boundary
        item.extra = struct.pack("<HH", 0xD935, padding - 4) + bytes(padding - 4)


def verify(path):
    with open(path, "rb") as raw, ZipFile(path) as apk:
        native = apk.getinfo("lib/arm64-v8a/libt4x_core.so")
        if native.compress_type != ZIP_STORED:
            raise ValueError("Native library must be stored uncompressed")
        for item in apk.infolist():
            if item.compress_type == ZIP_STORED:
                raw.seek(item.header_offset + 26)
                name_size, extra_size = struct.unpack("<HH", raw.read(4))
                boundary = 16384 if item.filename.endswith(".so") else 4
                if (item.header_offset + 30 + name_size + extra_size) % boundary:
                    raise ValueError(f"Unaligned APK entry: {item.filename}")
    print("PASS APK stored-entry alignment and uncompressed 16 KiB native payload")


if sys.argv[1:2] == ["--verify"]:
    verify(sys.argv[2])
    sys.exit(0)


resources, dex, output = sys.argv[1:]
with ZipFile(output, "w") as apk, ZipFile(resources) as linked, ZipFile(dex) as compiled:
    for source in (linked, compiled):
        for entry in source.infolist():
            if source is compiled and not (entry.filename.startswith("classes") and entry.filename.endswith(".dex")):
                continue
            item = copy.copy(entry)
            item.extra = b""
            if source is compiled:
                item.compress_type = ZIP_DEFLATED
            if item.filename == "resources.arsc":
                item.compress_type = ZIP_STORED
            if item.compress_type == ZIP_STORED:
                align(item, apk, 4)
            apk.writestr(item, source.read(entry))
    native = "lib/arm64-v8a/libt4x_core.so"
    item = ZipInfo(native)
    item.compress_type = ZIP_STORED
    align(item, apk, 16384)
    with open("build/staging/" + native, "rb") as library:
        apk.writestr(item, library.read())

verify(output)
