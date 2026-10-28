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
"""Tests for scripts/check-producer-profile.py (python3 -I scripts/test/check_producer_profile_test.py)."""
import importlib.machinery
import importlib.util
import os
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "..", "check-producer-profile.py")
loader = importlib.machinery.SourceFileLoader("check_producer_profile", SCRIPT)
spec = importlib.util.spec_from_loader("check_producer_profile", loader)
cpp = importlib.util.module_from_spec(spec)
loader.exec_module(cpp)

SUPERVISOR = """\
# -Dcardano.bean.mempool.atCapReject=true was disarmed (comment: must not count)
exec java \\
    -Dcardano.bean.libsodium.path="$LIBN/libsodium.dylib" \\
    -Dcardano.bean.leios.closure.peers=1.2.3.4:3001,5.6.7.8:3001 \\
    -Dcardano.bean.forge.poisonBench=true \\
    -Dcardano.bean.mempool.txcount=10000 \\
    -Dcardano.bean.leios.vote.trace.seats=0,1,2 \\
    -Xmx3g -jar x.jar
"""

PROFILE = """\
cardano.bean.libsodium.path=<elided>
cardano.bean.leios.closure.peers=<elided>
cardano.bean.forge.poisonBench=true
cardano.bean.mempool.txcount=10000
cardano.bean.leios.vote.trace.seats=<elided>
cli.forge=--forge-spin-to-boundary
"""


def drift(profile):
    return cpp.diff(cpp.profile_flags(profile), cpp.supervisor_flags(SUPERVISOR))


class CheckProducerProfile(unittest.TestCase):
    def test_extracts_only_live_flags(self):
        flags = cpp.supervisor_flags(SUPERVISOR)
        self.assertNotIn("cardano.bean.mempool.atCapReject", flags)
        self.assertEqual("10000", flags["cardano.bean.mempool.txcount"])
        self.assertEqual("$LIBN/libsodium.dylib", flags["cardano.bean.libsodium.path"])

    def test_agreement_has_no_problems(self):
        self.assertEqual([], drift(PROFILE))

    def test_missing_key(self):
        problems = drift(PROFILE.replace("cardano.bean.forge.poisonBench=true\n", ""))
        self.assertEqual(1, len(problems))
        self.assertIn("missing from profile: cardano.bean.forge.poisonBench", problems[0])

    def test_extra_key(self):
        problems = drift(PROFILE + "cardano.bean.forge.prebuildMs=0\n")
        self.assertEqual(1, len(problems))
        self.assertIn("extra in profile", problems[0])

    def test_different_value(self):
        problems = drift(PROFILE.replace("txcount=10000", "txcount=5000"))
        self.assertEqual(1, len(problems))
        self.assertIn("different value: cardano.bean.mempool.txcount", problems[0])

    def test_elided_key_must_be_recorded_as_elided(self):
        problems = drift(
            PROFILE.replace(
                "cardano.bean.leios.closure.peers=<elided>",
                "cardano.bean.leios.closure.peers=1.2.3.4:3001",
            )
        )
        self.assertEqual(1, len(problems))
        self.assertIn("should be recorded as <elided>", problems[0])


if __name__ == "__main__":
    unittest.main()
