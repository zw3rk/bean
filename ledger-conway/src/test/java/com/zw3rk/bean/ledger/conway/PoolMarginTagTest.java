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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A pool margin is a {@code UnitInterval}, and a {@code UnitInterval} carries tag 30 (defect J1).
 *
 * <p>The margin field is {@code sppMargin :: UnitInterval} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:459}, read at {@code :705}), a
 * {@code BoundedRatio UnitInterval Word64} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-545}). Its decoder asserts the tag
 * at every decoder version: below 12 it is {@code Plain.decodeRationalWithTag} ({@code
 * BaseTypes.hs:396-403} through {@code :428}; {@code assertTag 30}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-161, :180-188}: {@code
 * "Expected tag"} when the next token is not a tag), and from 12 {@code decodeIntegralRational}
 * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-265}). All
 * at cardano-ledger {@code a8202cd7f3}; the tag {@code cardano-ledger-conway-1.22.1.0} asserts it
 * the same way ({@code BaseTypes.hs:380-387}, {@code Plain.hs:159-161}). The optional tag of {@code
 * decodeRational} ({@code allowTag 30}) is the bare {@code Rational} decoder, which no pool
 * parameter uses.
 *
 * <p>Every input is hand-built from the rule's shape.
 */
final class PoolMarginTagTest {

  /** {@code [1, 2]}: the two terms with no tag. */
  private static final byte[] UNTAGGED_HALF = hex("82" + "01" + "02");

  /** {@code #6.30([1, 2])}. */
  private static final byte[] TAGGED_HALF = hex("d81e82" + "01" + "02");

  /** {@code [3, operator, vrf, pledge, cost, margin, reward_account, owners, relays, nil]}. */
  private static Case registration(String name, byte[] margin) {
    byte[] certificate =
        cat(
            hex("8a03"),
            h(28),
            h(32),
            hex("0000"),
            margin,
            ConwayCborDatasetWrappers.rewardAccount(),
            hex("80"),
            hex("80"),
            hex("f6"));
    return new Case(name, "hand-built", TailFieldFixtures.cert(certificate), hex("a0"));
  }

  private static double margin(Transaction tx) {
    return tx.certificates().certs().stream()
        .filter(Cert.PoolRegister.class::isInstance)
        .map(Cert.PoolRegister.class::cast)
        .findFirst()
        .orElseThrow()
        .margin();
  }

  @Test
  @DisplayName("(-) J1: a pool margin with no tag 30 is refused by every reader of the certificate")
  void anUntaggedMarginIsRefused() {
    Case c = registration("margin [1, 2] with no tag", UNTAGGED_HALF);

    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txOf(c), CONWAY),
        "the mempool wire decoder at protocol major 11");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txOf(c), DIJKSTRA),
        "the wire decoder at protocol major 12");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeTransaction(txOf(c)),
        "the era-unknown wire decoder");
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(c.body(), false),
        "the body re-read of the stake fold");
    assertThrows(
        RuntimeException.class,
        () -> StakeDelegationCerts.fromTxBody(c.body()),
        "the certificate reader of the stake fold");
    assertFalse(
        ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded(),
        "a fetched block does not keep the transaction decoded, so the fold registers no pool");
  }

  @Test
  @DisplayName("(+) the same margin under tag 30 is one half on every path")
  void aTaggedMarginStillDecodes() {
    Case c = registration("margin 30([1, 2])", TAGGED_HALF);

    assertEquals(0.5, margin(ConwayTx.decodeTransaction(txOf(c), CONWAY).body()), 0.0);
    assertEquals(0.5, margin(ConwayTx.decodeTransaction(txOf(c), DIJKSTRA).body()), 0.0);
    assertEquals(0.5, margin(ConwayTx.decodeTransaction(txOf(c)).body()), 0.0);
    assertEquals(0.5, margin(ConwayTx.decodeBody(c.body(), false)), 0.0);
    assertEquals(
        Ratio.of(1, 2),
        StakeDelegationCerts.fromTxBody(c.body()).poolRegistrations().get(0).params().margin());
    assertTrue(ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded());
  }

  @Test
  @DisplayName("(+) a margin under another tag is still refused")
  void aMarginUnderAnotherTagIsRefused() {
    Case c = registration("margin 29([1, 2])", hex("d81d82" + "01" + "02"));
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(txOf(c), CONWAY));
    assertThrows(RuntimeException.class, () -> StakeDelegationCerts.fromTxBody(c.body()));
  }
}
