#!/usr/bin/env python3
"""Flag hex literals in the catalogue that cannot be a whole number of bytes.

Transcribing a 64-character digest and dropping one character produces a
63-character string that still looks like a hash. It happened four times in this
catalogue, each time caught only because a reviewer recomputed the value. An odd
number of hex characters is always wrong, and it is the one signal that needs no
judgement — so this checks exactly that, and nothing else.

Deliberately not flagged, because each has too many honest instances to be worth
the noise: a length that is a valid byte count but not a size any hash uses (CBOR
fragments are arbitrary length), and 40-character git revisions.

Scope is the catalogue and the vectors — the artefacts an implementation is built
from. The reviews under reviews/ are historical records of what a reviewer wrote,
including where they quoted a defective value in order to correct it, so editing
them to satisfy a checker would falsify the record.
"""
from __future__ import annotations

import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

# Long enough to be a digest rather than a field value, and requiring at least
# one letter excludes decimal constants — the fixed-point catalogue is full of
# 70-digit integers that are numbers, not bytes.
# Not preceded by a decimal point and not followed by an exponent sign, so a number in
# scientific notation — "5.129…e-5" — is not mistaken for a digest whose only letter is
# its exponent. Requiring at least one letter already excludes plain decimal constants,
# of which the fixed-point findings have many.
HEXISH = re.compile(r"(?<![.\w])(?=[0-9a-f]*[a-f])([0-9a-f]{40,})(?![-+.\w])")


def main() -> int:
    problems: list[str] = []
    checked = 0
    targets = [("catalogue", "*.md"), ("vectors", "*/*.json")]
    for directory, pattern in targets:
        for path in sorted((ROOT / directory).glob(pattern)):
            for lineno, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
                for match in HEXISH.finditer(line):
                    literal = match.group(1)
                    checked += 1
                    if len(literal) % 2:
                        problems.append(
                            f"{path.relative_to(ROOT)}:{lineno}: {len(literal)} hex characters is "
                            f"not a whole number of bytes — {literal[:16]}\u2026{literal[-8:]}"
                        )
    print(f"checked {checked} hex literals of 40+ characters")
    if problems:
        print()
        for problem in problems:
            print(f"  {problem}")
        print()
        print("An odd length is a dropped or doubled character. Recompute it; do not guess.")
        return 1
    print("every hex literal is a whole number of bytes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
