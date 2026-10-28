#!/usr/bin/env -S python3 -I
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
"""Diff a producer profile against the live supervisor's java launch.

usage: python3 -I scripts/check-producer-profile.py PROFILE SUPERVISOR

PROFILE is a .properties file (node-app/src/test/resources/producer-profiles/*.properties);
SUPERVISOR is the operations repository's leios-supervisor.sh. Every uncommented
`-Dcardano.bean.KEY=VALUE` of the supervisor must appear in the profile with the same value.
Keys whose value is machine- or topology-specific (`*.path`, `leios.closure.peers`,
`leios.vote.trace.seats`) are ELIDED: the profile records `<elided>` and only presence is checked.
Exit 0 when they agree, 1 on drift (missing, extra, different), 2 on a usage or parse error.
"""
import re
import sys

PREFIX = "cardano.bean."
ELIDED_VALUE = "<elided>"
ELIDED_KEYS = {"cardano.bean.leios.closure.peers", "cardano.bean.leios.vote.trace.seats"}
FLAG = re.compile(r'-D(cardano\.bean\.[A-Za-z0-9_.\-]+)=("[^"]*"|\'[^\']*\'|[^\s\\]*)')


def is_elided(key):
    return key in ELIDED_KEYS or key.endswith(".path")


def supervisor_flags(text):
    """The -Dcardano.bean.* flags on non-comment lines (comments only mention them)."""
    flags = {}
    for line in text.splitlines():
        if line.lstrip().startswith("#"):
            continue
        for key, value in FLAG.findall(line):
            if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
                value = value[1:-1]
            flags[key] = value
    return flags


def profile_flags(text):
    """The cardano.bean.* keys of a .properties file (cli.* and comments are ignored)."""
    flags = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        if key.startswith(PREFIX):
            flags[key] = value.strip()
    return flags


def diff(profile, supervisor):
    problems = []
    for key in sorted(supervisor):
        if key not in profile:
            problems.append("missing from profile: %s=%s" % (key, supervisor[key]))
        elif is_elided(key):
            if profile[key] != ELIDED_VALUE:
                problems.append("%s should be recorded as %s" % (key, ELIDED_VALUE))
        elif profile[key] != supervisor[key]:
            problems.append(
                "different value: %s profile=%s supervisor=%s"
                % (key, profile[key], supervisor[key])
            )
    for key in sorted(profile):
        if key not in supervisor:
            problems.append("extra in profile (not in supervisor launch): %s" % key)
    return problems


def main(argv):
    if len(argv) != 3:
        sys.stderr.write(__doc__)
        return 2
    try:
        with open(argv[1], encoding="utf-8") as f:
            profile = profile_flags(f.read())
        with open(argv[2], encoding="utf-8") as f:
            supervisor = supervisor_flags(f.read())
    except OSError as e:
        sys.stderr.write("error: %s\n" % e)
        return 2
    if not supervisor:
        sys.stderr.write("error: no -Dcardano.bean.* flags found in %s\n" % argv[2])
        return 2
    problems = diff(profile, supervisor)
    for p in problems:
        print("✗ " + p)
    if problems:
        print("producer profile has drifted from the supervisor (%d)" % len(problems))
        return 1
    print("✓ producer profile matches the supervisor launch (%d keys)" % len(supervisor))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
