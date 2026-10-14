/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.list1;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireAccepted;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;

import com.zw3rk.bean.ledger.conway.TailFieldFixtures.Pair;
import org.junit.jupiter.api.Test;

/**
 * The guardrail policy hash of a parameter change or treasury withdrawal, the constitution script
 * hash, {@code required_signers}, {@code script_data_hash} and {@code auxiliary_data_hash} are
 * fixed-size hashes: a {@code ScriptHash} and a {@code KeyHash} are 28 bytes, a {@code SafeHash} 32
 * ({@code Procedures.hs:932-946, :1036-1046}; {@code DecCBOR.hs:547-553} at {@code a8202cd7f3}).
 * Hand-built; mirrors {@code dijkstra:gov_action/invalid-zap-1/00043-be0b9c52230d07b6} and {@code
 * 00073-0f9b193248837b89}.
 */
final class ScriptAndBodyHashBoundTest {

  @Test
  void aGuardrailPolicyHashOfTheWrongSizeIsRefused() {
    assertBounded(
        bodyPair(
            "parameter_change policy hash 27",
            "dijkstra:gov_action/invalid-zap-1/00043-be0b9c52230d07b6",
            proposal(cat(hex("8400f6a1001a000186a0"), h(28)), GOOD_ANCHOR),
            proposal(cat(hex("8400f6a1001a000186a0"), h(27)), GOOD_ANCHOR)));
    assertBounded(
        bodyPair(
            "treasury_withdrawals policy hash 29",
            "(no tail sample of this arm)",
            proposal(cat(hex("8302a1"), rewardAccount(), hex("01"), h(28)), GOOD_ANCHOR),
            proposal(cat(hex("8302a1"), rewardAccount(), hex("01"), h(29)), GOOD_ANCHOR)));
    assertBounded(
        bodyPair(
            "new_constitution script hash 27",
            "dijkstra:gov_action/invalid-zap-1/00073-0f9b193248837b89",
            proposal(cat(hex("8305f682"), GOOD_ANCHOR, h(28)), GOOD_ANCHOR),
            proposal(cat(hex("8305f682"), GOOD_ANCHOR, h(27)), GOOD_ANCHOR)));
  }

  @Test
  void aNilGuardrailPolicyStaysValid() {
    assertBounded(
        bodyPair(
            "parameter_change nil policy",
            "-",
            proposal(cat(hex("8400f6a1001a000186a0"), hex("f6")), GOOD_ANCHOR),
            proposal(cat(hex("8400f6a1001a000186a0"), h(1)), GOOD_ANCHOR)));
  }

  @Test
  void theBodyHashFieldsAreFixedSize() {
    assertBounded(
        bodyPair(
            "required_signers key hash 27",
            "-",
            bodyWith(14, list1(h(28))),
            bodyWith(14, list1(h(27)))));
    // A credential element is a Dijkstra guard (Q9): before decoder version 12 an array element is
    // refused whatever its hash, so the hash bound is asserted where the credential is read.
    Pair credential =
        bodyPair(
            "required_signers credential hash 27",
            "-",
            bodyWith(14, list1(cat(hex("8200"), h(28)))),
            bodyWith(14, list1(cat(hex("8200"), h(27)))));
    assertWireAccepted(credential.ok(), DIJKSTRA);
    assertWireRefused(credential.bad(), DIJKSTRA);
    assertBounded(bodyPair("script_data_hash 31", "-", bodyWith(11, h(32)), bodyWith(11, h(31))));
    assertBounded(bodyPair("auxiliary_data_hash 31", "-", bodyWith(7, h(32)), bodyWith(7, h(31))));
  }
}
