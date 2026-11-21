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
"""Deterministic zip archives for the Windows node distribution.

  create PARENT NAME OUT.zip   archive PARENT/NAME as NAME/…: sorted entries, every timestamp
                               1980-01-01 00:00:00, deflate level 9, unix mode bits recorded
  check  ZIP NAME              fail unless every entry sits under NAME/, with no absolute path,
                               no `..`, no symlink and no duplicate name
  extract ZIP DEST             extract into DEST (after `check`)

The tar.gz platforms use GNU tar for the same guarantees; Windows users expect a .zip.
"""
import os
import stat
import sys
import zipfile

EPOCH = (1980, 1, 1, 0, 0, 0)


def create(parent, name, out):
    root = os.path.join(parent, name)
    entries = []
    for directory, subdirs, files in os.walk(root):
        subdirs.sort()
        rel_dir = os.path.relpath(directory, parent).replace(os.sep, "/")
        entries.append((rel_dir + "/", directory))
        for file in sorted(files):
            entries.append((rel_dir + "/" + file, os.path.join(directory, file)))
    entries.sort()
    with zipfile.ZipFile(out, "w") as archive:
        for arcname, path in entries:
            mode = os.lstat(path).st_mode
            if stat.S_ISLNK(mode):
                raise SystemExit(f"✗ refusing to archive a symlink: {path}")
            info = zipfile.ZipInfo(arcname, date_time=EPOCH)
            info.create_system = 3  # unix, so the mode bits below are meaningful
            if arcname.endswith("/"):
                info.external_attr = ((stat.S_IFDIR | 0o755) << 16) | 0x10
                archive.writestr(info, b"")
            else:
                info.external_attr = (stat.S_IFREG | stat.S_IMODE(mode)) << 16
                info.compress_type = zipfile.ZIP_DEFLATED
                with open(path, "rb") as handle:
                    archive.writestr(info, handle.read(), compresslevel=9)


def check(path, name):
    seen = set()
    with zipfile.ZipFile(path) as archive:
        for info in archive.infolist():
            entry = info.filename
            parts = entry.rstrip("/").split("/")
            if entry.startswith("/") or "\\" in entry or ":" in entry or ".." in parts:
                raise SystemExit(f"✗ unsafe path in archive: {entry}")
            if parts[0] != name:
                raise SystemExit(f"✗ archive entry outside {name}/: {entry}")
            kind = stat.S_IFMT(info.external_attr >> 16)
            if kind not in (0, stat.S_IFREG, stat.S_IFDIR):
                raise SystemExit(f"✗ forbidden archive member type: {entry}")
            if entry in seen:
                raise SystemExit(f"✗ duplicate archive entry: {entry}")
            seen.add(entry)
    if not seen:
        raise SystemExit("✗ empty archive")


def extract(path, dest):
    with zipfile.ZipFile(path) as archive:
        for info in archive.infolist():
            target = os.path.join(dest, *info.filename.rstrip("/").split("/"))
            if info.is_dir():
                os.makedirs(target, exist_ok=True)
                continue
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with archive.open(info) as source, open(target, "wb") as sink:
                sink.write(source.read())
            mode = stat.S_IMODE(info.external_attr >> 16)
            if mode:
                os.chmod(target, mode)


def main(argv):
    if len(argv) == 5 and argv[1] == "create":
        create(argv[2], argv[3], argv[4])
    elif len(argv) == 4 and argv[1] == "check":
        check(argv[2], argv[3])
    elif len(argv) == 4 and argv[1] == "extract":
        extract(argv[2], argv[3])
    else:
        print(__doc__, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
