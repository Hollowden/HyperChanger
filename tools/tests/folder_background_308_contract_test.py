"""Validate the folder leaf's Dart object headers against a local 308 libapp.so.

No proprietary binary is stored in the repository. This catches a wrong class
ID even when the assembly compiles and the function-entry guards still match.
"""
from pathlib import Path
import re
import struct
import sys

root = Path(__file__).resolve().parents[2]
assembly = (root / "app/src/main/cpp/targets/home/folder_background_arm64.S").read_text(encoding="utf-8")
native = (root / "app/src/main/cpp/targets/home/folder_spacing.cpp").read_text(encoding="utf-8")
assert len(sys.argv) == 2, "Provide the installed launcher 308 libapp.so"
blob = Path(sys.argv[1]).read_bytes()
assert blob[0x1d8:0x1e8].hex() == "4f1bdaed4b587838fb2dd5ed66cb8d6a", "Unreviewed image"


def allocator_header(address, register=2):
    first, second = struct.unpack_from("<II", blob, address)
    assert first & 0xffe0001f == (0xd2800000 | register)
    assert second & 0xffe0001f == (0xf2a00000 | register)
    return ((first >> 5) & 0xffff) | (((second >> 5) & 0xffff) << 16)


# Allocator callees were resolved from each named class's copy/lerp/build body
# in this image's embedded GNU debug symbols, rather than by CID arithmetic.
allocators = {
    "fill": 0x1a3bacc, "stroke": 0x1a3bacc, "radius": 0x1a54b78,
    "corners": 0x1a54ca8, "side": 0x1ad4040, "shape": 0x1b40aa8,
    "decoration": 0x1ad41dc, "widget": 0x1ba0c5c, "closure": 0x1ceafa4,
    "builder": 0x1b88434, "ignore_pointer": 0x1a89840, "positioned": 0x1a81310,
    "matrix": 0x1a28b28, "alignment": 0x1a5467c, "transform": 0x1b88230,
}
for name, address in allocators.items():
    match = re.search(r"header " + name + r", (0x[0-9a-f]+), (0x[0-9a-f]+)", assembly)
    assert match, name
    low, high = (int(value, 16) for value in match.groups())
    register = 4 if name == "closure" else 2
    assert low | (high << 16) == allocator_header(address, register), f"Wrong Dart class/size: {name}"

expected_sites = {
    "progress": 0x156e264,
    "transform": 0x156e2b4,
    "size": 0x156e2d0,
    "children": 0x1573e90,
}
sites = re.findall(r"FolderSite\{(0x[0-9a-f]+), folder_background_(\w+), \{([^}]+)\}", native)
assert len(sites) == len(expected_sites)
for rva, name, words in sites:
    address = int(rva, 16)
    assert address == expected_sites[name]
    assert struct.unpack_from("<5I", blob, address - 8) == tuple(int(word, 16) for word in words.split(", ")), name

# The icon dimensions come from its own spans and scale. Expanded dimensions
# use a separate Rx double. Both rects are refreshed by the native progress path.
for rva, word in {
    0xb98ac4: 0xb8477001, 0xb98bd0: 0xb8716882, 0xb98ed8: 0xb8447023,
    0xb99708: 0xb8043040, 0xb99810: 0xb803f020,
    0xb9986c: 0xb84af001, 0xb998b8: 0xb84af020, 0x1914010: 0xb8413020,
    0xb99914: 0xf841f002, 0xb99918: 0xf8427003, 0xb99958: 0x97f75632,
    0xb99a38: 0x97fa7689, 0xb9867c: 0x940014e0,
}.items():
    assert struct.unpack_from("<I", blob, rva)[0] == word, hex(rva)
print("PASS: 308 folder widget allocators, animation call sites and native progress layout")
