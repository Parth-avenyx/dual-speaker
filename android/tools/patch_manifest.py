"""Rewrites the placeholder attribute in a compiled (binary) AndroidManifest.xml.

The Ubuntu aapt only knows Android 6 attributes. We compile android:maxLines as a
stand-in and swap its resource ID for android:foregroundServiceType. Android reads
manifest attributes by resource ID, so the value (32 = mediaProjection) is kept.
"""
import struct, sys, zipfile, shutil, os

MAX_LINES = 0x01010153
FGS_TYPE = 0x01010599

def patch(axml: bytes) -> bytes:
    b = bytearray(axml)
    pos = 8                                     # skip file header
    while pos < len(b):
        ctype, hsize, csize = struct.unpack_from("<HHI", b, pos)
        if ctype == 0x0180:                     # RES_XML_RESOURCE_MAP_TYPE
            n = (csize - hsize) // 4
            ids = list(struct.unpack_from("<%dI" % n, b, pos + hsize))
            if ids.count(MAX_LINES) != 1:
                raise SystemExit("placeholder attribute not found exactly once")
            if FGS_TYPE in ids:
                raise SystemExit("already patched")
            i = ids.index(MAX_LINES)
            struct.pack_into("<I", b, pos + hsize + 4 * i, FGS_TYPE)
            return bytes(b)
        pos += csize
    raise SystemExit("resource map not found")

def main(apk):
    tmp = apk + ".tmp"
    with zipfile.ZipFile(apk) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            if item.filename == "AndroidManifest.xml":
                data = patch(data)
            zout.writestr(item, data)
    shutil.move(tmp, apk)
    print("manifest patched: foregroundServiceType")

if __name__ == "__main__":
    main(sys.argv[1])
