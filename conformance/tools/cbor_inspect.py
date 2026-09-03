#!/usr/bin/env python3
"""Structural CBOR inspector for conformance work.

An ordinary CBOR decoder throws away exactly what this catalogue is about:
whether a length was definite or indefinite, which tag wrapped a value, the
order keys appeared in, and where each item starts and ends. This reads a CBOR
stream and reports that structure, so a vector can cite an offset and a shape
rather than a description.

Usage:
    python3 tools/cbor_inspect.py FILE [--depth N] [--offset N] [--length N]
    python3 tools/cbor_inspect.py --hex 9f0102ff
"""
from __future__ import annotations

import argparse
import sys
from dataclasses import dataclass, field

MAJOR = {
    0: "uint", 1: "nint", 2: "bytes", 3: "text",
    4: "array", 5: "map", 6: "tag", 7: "simple",
}
INDEFINITE = 31
BREAK = 0xFF


@dataclass
class Item:
    offset: int
    major: int
    kind: str
    value: object = None
    length: int | None = None          # element/byte count, None when indefinite
    indefinite: bool = False
    children: list["Item"] = field(default_factory=list)
    end: int = 0

    @property
    def size(self) -> int:
        return self.end - self.offset


class Reader:
    def __init__(self, data: bytes) -> None:
        self.data = data
        self.pos = 0

    def byte(self) -> int:
        if self.pos >= len(self.data):
            raise ValueError(f"truncated at offset {self.pos}")
        b = self.data[self.pos]
        self.pos += 1
        return b

    def take(self, n: int) -> bytes:
        if self.pos + n > len(self.data):
            raise ValueError(f"truncated: wanted {n} bytes at offset {self.pos}")
        out = self.data[self.pos : self.pos + n]
        self.pos += n
        return out

    def head(self) -> tuple[int, int, bool]:
        """Return (major, argument, indefinite) for one head byte plus its argument."""
        initial = self.byte()
        major, info = initial >> 5, initial & 0x1F
        if info < 24:
            return major, info, False
        if info == 24:
            return major, self.byte(), False
        if info in (25, 26, 27):
            width = 2 ** (info - 24)
            return major, int.from_bytes(self.take(width), "big"), False
        if info == INDEFINITE:
            return major, 0, True
        raise ValueError(f"reserved additional-information {info} at offset {self.pos - 1}")

    def item(self) -> Item:
        offset = self.pos
        major, arg, indefinite = self.head()
        node = Item(offset=offset, major=major, kind=MAJOR[major], indefinite=indefinite)

        if major in (0, 1):
            node.value = arg if major == 0 else -1 - arg
        elif major in (2, 3):
            if indefinite:
                chunks = []
                while self.data[self.pos] != BREAK:
                    chunks.append(self.item())
                self.pos += 1
                node.children = chunks
                node.value = b"".join(c.value for c in chunks) if major == 2 else "".join(
                    c.value for c in chunks
                )
            else:
                node.length = arg
                raw = self.take(arg)
                node.value = raw if major == 2 else raw.decode("utf-8", "replace")
        elif major in (4, 5):
            count = None if indefinite else arg
            node.length = count
            wanted = (2 * count) if (major == 5 and count is not None) else count
            if indefinite:
                while self.data[self.pos] != BREAK:
                    node.children.append(self.item())
                self.pos += 1
            else:
                for _ in range(wanted or 0):
                    node.children.append(self.item())
        elif major == 6:
            node.value = arg  # tag number
            node.children.append(self.item())
        elif major == 7:
            node.value = {20: False, 21: True, 22: None, 23: "undefined"}.get(arg, f"simple({arg})")
        node.end = self.pos
        return node


def render(node: Item, depth: int, max_depth: int, out: list[str], indent: int = 0) -> None:
    pad = "  " * indent
    shape = "indefinite" if node.indefinite else "definite"
    if node.kind in ("array", "map"):
        count = "?" if node.indefinite else node.length
        head = f"{pad}@{node.offset} {node.kind}({count}) {shape} size={node.size}"
        if node.kind == "map":
            keys = [
                k.value.hex() if isinstance(k.value, bytes) else k.value
                for k in node.children[0::2]
            ]
            head += f" keys={keys}"
        out.append(head)
        if indent < max_depth:
            for child in node.children:
                render(child, depth, max_depth, out, indent + 1)
    elif node.kind == "tag":
        out.append(f"{pad}@{node.offset} tag({node.value}) size={node.size}")
        if indent < max_depth:
            render(node.children[0], depth, max_depth, out, indent + 1)
    elif node.kind == "bytes":
        preview = node.value[:16].hex() + ("..." if len(node.value) > 16 else "")
        out.append(f"{pad}@{node.offset} bytes[{len(node.value)}] {shape} {preview}")
    else:
        out.append(f"{pad}@{node.offset} {node.kind} {node.value!r} size={node.size}")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", nargs="?")
    parser.add_argument("--hex", help="inspect a hex string instead of a file")
    parser.add_argument("--depth", type=int, default=3)
    parser.add_argument("--offset", type=int, default=0)
    parser.add_argument("--length", type=int)
    args = parser.parse_args(argv[1:])

    if args.hex:
        data = bytes.fromhex(args.hex)
    elif args.file:
        data = open(args.file, "rb").read()
    else:
        parser.print_help()
        return 2

    data = data[args.offset : (args.offset + args.length) if args.length else None]
    reader = Reader(data)
    out: list[str] = []
    node = reader.item()
    render(node, 0, args.depth, out)
    print("\n".join(out))
    if reader.pos != len(data):
        print(f"\ntrailing bytes: {len(data) - reader.pos} (stream ends at offset {reader.pos})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
