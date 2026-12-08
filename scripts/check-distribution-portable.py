#!/usr/bin/env python3
#
# Copyright 2026 zw3rk pte. ltd.
# Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Fail closed unless an unpacked node distribution runs on a stock host.

Run through scripts/check-distribution-portable.sh. It rejects:
  * any b"/nix/store" byte string in any shipped file, including every entry of every jar/zip
    (recursively), so a build path cannot hide in a compressed resource;
  * an ELF interpreter outside the glibc loaders, any RPATH/RUNPATH, a DT_NEEDED outside the glibc
    base set, or a GLIBC_x.y symbol version newer than --max-glibc (default 2.35, ubuntu-22.04);
  * a Mach-O dylib load command or LC_RPATH outside /usr/lib, /System, @rpath, @loader_path, or a
    minimum macOS newer than --max-macos (default 11.0);
  * a PE import (normal or delay-load) outside the Windows system DLL set.

Standard library only, so it runs on every install-test image (Debian/Ubuntu, macOS, Windows).
"""
import argparse
import io
import os
import re
import struct
import sys
import zipfile

NIX = b"/nix/store"
ELF_NEEDED_ALLOWED = re.compile(
    r"^(libc\.so\.6|libm\.so\.6|libpthread\.so\.0|libdl\.so\.2|librt\.so\.1|"
    r"ld-linux-x86-64\.so\.2|ld-linux-aarch64\.so\.1)$")
ELF_INTERP_ALLOWED = {"/lib64/ld-linux-x86-64.so.2", "/lib/ld-linux-aarch64.so.1"}
MACHO_PREFIXES = ("/usr/lib/", "/System/", "@rpath/", "@loader_path/")
MACHO_RPATH_PREFIXES = ("@loader_path", "@executable_path")
PE_ALLOWED = re.compile(
    r"^(kernel32|ntdll|msvcrt|ucrtbase|advapi32|bcrypt|ws2_32|user32|"
    r"api-ms-win-(crt|core)-[a-z0-9-]+)\.dll$", re.IGNORECASE)


class Report:
    def __init__(self):
        self.errors = []
        self.binaries = []

    def fail(self, path, message):
        self.errors.append(f"{path}: {message}")


def version_tuple(text):
    return tuple(int(p) for p in text.split("."))


# ------------------------------------------------------------------------------------------- ELF
def check_elf(path, data, report, max_glibc):
    if data[4] != 2:
        report.fail(path, "32-bit ELF is not a supported distribution binary")
        return
    endian = "<" if data[5] == 1 else ">"
    (phoff, shoff) = struct.unpack_from(endian + "QQ", data, 0x20)
    (phentsize, phnum) = struct.unpack_from(endian + "HH", data, 0x36)
    loads, dynamic, interp = [], None, None
    for i in range(phnum):
        off = phoff + i * phentsize
        p_type, _flags, p_offset, p_vaddr, _paddr, p_filesz = struct.unpack_from(
            endian + "IIQQQQ", data, off)
        if p_type == 1:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == 2:
            dynamic = (p_offset, p_filesz)
        elif p_type == 3:
            interp = data[p_offset:p_offset + p_filesz].rstrip(b"\0").decode("utf-8", "replace")

    def to_offset(vaddr):
        for start, offset, size in loads:
            if start <= vaddr < start + size:
                return offset + (vaddr - start)
        raise ValueError(f"address {vaddr:#x} outside every PT_LOAD segment")

    if interp is not None and interp not in ELF_INTERP_ALLOWED:
        report.fail(path, f"ELF interpreter outside the system loaders: {interp}")
    needed, rpaths, glibc = [], [], []
    if dynamic is not None:
        entries = {}
        for i in range(dynamic[1] // 16):
            tag, value = struct.unpack_from(endian + "qQ", data, dynamic[0] + i * 16)
            if tag == 0:
                break
            entries.setdefault(tag, []).append(value)
        strtab = to_offset(entries[5][0]) if 5 in entries else None

        def string(offset):
            end = data.index(b"\0", strtab + offset)
            return data[strtab + offset:end].decode("utf-8", "replace")

        if strtab is not None:
            needed = [string(v) for v in entries.get(1, [])]
            rpaths = [string(v) for v in entries.get(15, []) + entries.get(29, [])]
            # DT_VERNEED (0x6ffffffe) / DT_VERNEEDNUM (0x6fffffff): the GLIBC_x.y versions required.
            if 0x6FFFFFFE in entries:
                cursor = to_offset(entries[0x6FFFFFFE][0])
                for _ in range(entries.get(0x6FFFFFFF, [0])[0]):
                    _ver, cnt, _file, aux, nxt = struct.unpack_from(endian + "HHIII", data, cursor)
                    acursor = cursor + aux
                    for _ in range(cnt):
                        _hash, _flags, _other, name, anext = struct.unpack_from(
                            endian + "IHHII", data, acursor)
                        label = string(name)
                        if label.startswith("GLIBC_") and re.match(r"^GLIBC_[0-9.]+$", label):
                            glibc.append(version_tuple(label[6:]))
                        if anext == 0:
                            break
                        acursor += anext
                    if nxt == 0:
                        break
                    cursor += nxt
    for name in needed:
        if not ELF_NEEDED_ALLOWED.match(name):
            report.fail(path, f"DT_NEEDED outside the glibc base set: {name}")
    for rpath in rpaths:
        report.fail(path, f"ELF RPATH/RUNPATH is not allowed: {rpath}")
    top = max(glibc) if glibc else None
    if top is not None and top > max_glibc:
        report.fail(path, "needs GLIBC_%s, newer than the %s baseline" % (
            ".".join(map(str, top)), ".".join(map(str, max_glibc))))
    report.binaries.append(
        f"ELF    {path}: needed={','.join(needed) or '-'} "
        f"glibc>={'.'.join(map(str, top)) if top else '-'} rpath={'-' if not rpaths else rpaths}")


# ---------------------------------------------------------------------------------------- Mach-O
LC_NAMES = {0x0C: "LC_LOAD_DYLIB", 0x0D: "LC_ID_DYLIB", 0x18 | 0x80000000: "LC_LOAD_WEAK_DYLIB",
            0x1F | 0x80000000: "LC_REEXPORT_DYLIB", 0x20: "LC_LAZY_LOAD_DYLIB",
            0x23 | 0x80000000: "LC_LOAD_UPWARD_DYLIB"}


def check_macho_slice(path, data, base, report, max_macos):
    magic = struct.unpack_from("<I", data, base)[0]
    if magic != 0xFEEDFACF:
        report.fail(path, f"unsupported Mach-O slice magic {magic:#x}")
        return
    ncmds, _sizeofcmds = struct.unpack_from("<II", data, base + 16)
    cursor = base + 32
    loads, minos = [], None
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", data, cursor)
        if cmd in LC_NAMES:
            name_off = struct.unpack_from("<I", data, cursor + 8)[0]
            raw = data[cursor + name_off:cursor + cmdsize]
            name = raw.split(b"\0", 1)[0].decode("utf-8", "replace")
            loads.append(name)
            if not name.startswith(MACHO_PREFIXES):
                report.fail(path, f"{LC_NAMES[cmd]} outside the system/@rpath set: {name}")
        elif cmd == 0x8000001C:  # LC_RPATH
            name_off = struct.unpack_from("<I", data, cursor + 8)[0]
            name = data[cursor + name_off:cursor + cmdsize].split(b"\0", 1)[0].decode()
            if not name.startswith(MACHO_RPATH_PREFIXES):
                report.fail(path, f"LC_RPATH outside @loader_path/@executable_path: {name}")
        elif cmd == 0x32:  # LC_BUILD_VERSION
            encoded = struct.unpack_from("<I", data, cursor + 12)[0]
            minos = (encoded >> 16, (encoded >> 8) & 0xFF)
        elif cmd == 0x24:  # LC_VERSION_MIN_MACOSX
            encoded = struct.unpack_from("<I", data, cursor + 8)[0]
            minos = (encoded >> 16, (encoded >> 8) & 0xFF)
        cursor += cmdsize
    if minos is not None and minos > max_macos:
        report.fail(path, "minimum macOS %d.%d is newer than %d.%d" % (minos + max_macos))
    report.binaries.append(
        f"Mach-O {path}: minos={'%d.%d' % minos if minos else '-'} dylibs={','.join(loads)}")


def check_macho(path, data, report, max_macos):
    magic = struct.unpack_from(">I", data, 0)[0]
    if magic == 0xCAFEBABE:
        nfat = struct.unpack_from(">I", data, 4)[0]
        for i in range(nfat):
            _cpu, _sub, offset, _size, _align = struct.unpack_from(">IIIII", data, 8 + i * 20)
            check_macho_slice(path, data, offset, report, max_macos)
    else:
        check_macho_slice(path, data, 0, report, max_macos)


# -------------------------------------------------------------------------------------------- PE
def check_pe(path, data, report):
    pe = struct.unpack_from("<I", data, 0x3C)[0]
    if data[pe:pe + 4] != b"PE\0\0":
        return False
    nsections, = struct.unpack_from("<H", data, pe + 6)
    opt_size, = struct.unpack_from("<H", data, pe + 20)
    opt = pe + 24
    magic, = struct.unpack_from("<H", data, opt)
    dirs = opt + (112 if magic == 0x20B else 96)
    sections = []
    sec = opt + opt_size
    for i in range(nsections):
        vsize, vaddr, rawsize, rawptr = struct.unpack_from("<IIII", data, sec + i * 40 + 8)
        sections.append((vaddr, max(vsize, rawsize), rawptr))

    def to_offset(rva):
        for vaddr, size, rawptr in sections:
            if vaddr <= rva < vaddr + size:
                return rawptr + (rva - vaddr)
        raise ValueError(f"RVA {rva:#x} outside every section")

    def cstring(offset):
        return data[offset:data.index(b"\0", offset)].decode("ascii", "replace")

    imports = []
    for index, stride, name_at in ((1, 20, 12), (13, 32, 4)):  # import table, delay-load table
        rva, size = struct.unpack_from("<II", data, dirs + index * 8)
        if rva == 0 or size == 0:
            continue
        cursor = to_offset(rva)
        while True:
            name_rva, = struct.unpack_from("<I", data, cursor + name_at)
            if name_rva == 0:
                break
            imports.append(cstring(to_offset(name_rva)))
            cursor += stride
    for name in imports:
        if not PE_ALLOWED.match(name):
            report.fail(path, f"PE import outside the Windows system DLLs: {name}")
    report.binaries.append(f"PE     {path}: imports={','.join(imports) or '-'}")
    return True


# ------------------------------------------------------------------------------------ store scan
def scan_archive(label, data, report, depth=0):
    try:
        archive = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        report.fail(label, "unreadable jar/zip")
        return
    with archive:
        for info in archive.infolist():
            if info.is_dir():
                continue
            entry = archive.read(info)
            where = f"{label}!{info.filename}"
            if NIX in entry or NIX in info.filename.encode():
                report.fail(where, "contains a /nix/store reference")
            if depth < 3 and info.filename.lower().endswith((".jar", ".zip")):
                scan_archive(where, entry, report, depth + 1)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("root", help="unpacked distribution directory (or any directory of binaries)")
    parser.add_argument("--max-glibc", default="2.35")
    parser.add_argument("--max-macos", default="11.0")
    parser.add_argument("--quiet", action="store_true")
    args = parser.parse_args()
    root = os.path.abspath(args.root)
    if not os.path.isdir(root):
        print(f"✗ not a directory: {root}", file=sys.stderr)
        return 2
    max_glibc = version_tuple(args.max_glibc)
    max_macos = version_tuple(args.max_macos)[:2]
    report = Report()
    files = 0
    for directory, subdirs, names in os.walk(root):
        subdirs.sort()
        for name in sorted(names):
            full = os.path.join(directory, name)
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            if os.path.islink(full):
                report.fail(rel, "symlink in a distribution")
                continue
            with open(full, "rb") as handle:
                data = handle.read()
            files += 1
            if NIX in data:
                report.fail(rel, "contains a /nix/store reference")
            try:
                if rel.startswith("runtime/"):
                    # Bundled jlink Java runtime (upstream Temurin): still checked for /nix/store
                    # bytes (above) and symlinks, plus nested archives; skip the lib-native/
                    # RPATH and glibc-base-set rules since JDK internals link $ORIGIN/@rpath and
                    # sibling libjvm/libjava/libjli libraries by design.
                    if data[:4] == b"PK\x03\x04":
                        scan_archive(rel, data, report)
                elif data[:4] == b"\x7fELF":
                    check_elf(rel, data, report, max_glibc)
                elif data[:4] in (b"\xcf\xfa\xed\xfe", b"\xca\xfe\xba\xbe") and (
                        data[:4] != b"\xca\xfe\xba\xbe" or struct.unpack_from(">I", data, 4)[0] < 16):
                    check_macho(rel, data, report, max_macos)
                elif data[:2] == b"MZ" and len(data) > 0x40:
                    check_pe(rel, data, report)
                elif data[:4] == b"PK\x03\x04":
                    scan_archive(rel, data, report)
            except (struct.error, ValueError, IndexError) as error:
                report.fail(rel, f"malformed binary: {error}")
    if not args.quiet:
        for line in report.binaries:
            print(f"  {line}")
    if report.errors:
        for error in report.errors:
            print(f"✗ {error}", file=sys.stderr)
        print(f"✗ distribution is not portable: {len(report.errors)} problem(s)", file=sys.stderr)
        return 1
    print(f"PASS: portable distribution ({files} files, {len(report.binaries)} native binaries, "
          f"no /nix/store reference, system-only dependencies)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
