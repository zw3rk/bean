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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>Q16</b>): the reward account of a pool registration is an account address,
 * in the stake fold and in the transaction decoder, and not any 29 bytes.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: {@code sppAccountAddress} is an {@code
 * AccountAddress} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:460,
 * :706}), whose {@code DecCBOR} is {@code fromCborAccountAddress} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:387-389}). {@code decodeAccountAddressT}
 * fails with "Invalid header for the account address" unless {@code headerIsAccountAddress}, {@code
 * header .&. 0b11101110 == 0b11100000} ({@code Address.hs:930-932, :938-955}): the header is {@code
 * e0}, {@code e1}, {@code f0} or {@code f1}, at every decoder version. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same decoder ({@code Address.hs:387-389, :923-925,
 * :931-948}; {@code StakePool.hs:427, :559}).
 *
 * <p>The defect: both readers checked the length only. The stake fold read bit 4 of any header as
 * the kind of credential and stored bytes 1 to 28 as the pool's reward credential, so the payment
 * key of an enterprise address became a stake credential that the pool's leader reward was later
 * credited to. The transaction decoder kept the bytes, so the registration stayed decoded in a
 * block that no node decodes.
 */
final class Regression_q16_pool_reward_account_is_an_account_address {

  /** Headers of 29-byte addresses that are not account addresses. */
  private static final int[] NOT_ACCOUNT_HEADERS = {
    0x61, // enterprise, key payment credential, mainnet (type 6)
    0x71, // enterprise, script payment credential (type 7)
    0x01, // base address (type 0)
    0x41, // pointer address (type 4)
    0xe2, // a type-14 header with a network id of 2
    0xef, // a type-14 header with the low nibble full
    0xf3 // a type-15 header with a network id of 3
  };

  /** A 29-byte reward account: {@code header}, then 28 bytes of {@code 0x5a}. */
  private static byte[] account(int header) {
    byte[] account = filled(29, 0x5a);
    account[0] = (byte) header;
    return account;
  }

  /** {@code [3, operator, vrf, pledge, cost, margin, reward_account, owners, relays, nil]}. */
  private static Case registration(int header) {
    byte[] certificate =
        cat(
            hex("8a03"),
            h(28),
            h(32),
            hex("0000d81e820102"),
            bstr(account(header)),
            hex("80"),
            hex("80"),
            hex("f6"));
    return new Case(
        "reward account with header " + Integer.toHexString(header),
        "Address.hs:930-932, :938-955",
        TailFieldFixtures.cert(certificate),
        hex("a0"));
  }

  private static Credential foldRewardAccount(Case c) {
    return StakeDelegationCerts.fromTxBody(c.body())
        .poolRegistrations()
        .get(0)
        .params()
        .rewardAccount();
  }

  private static byte[] wireRewardAccount(Case c, int major) {
    return ConwayTx.decodeTransaction(txOf(c), major).body().certificates().certs().stream()
        .filter(Cert.PoolRegister.class::isInstance)
        .map(Cert.PoolRegister.class::cast)
        .findFirst()
        .orElseThrow()
        .rewardAccount();
  }

  // ---- fails before the fix --------------------------------------------------------------------

  /** The stake fold stored the hash of such an address as the pool's reward credential. */
  @Test
  void theStakeFoldRefusesARewardAccountThatIsNoAccountAddress() {
    for (int header : NOT_ACCOUNT_HEADERS) {
      Case c = registration(header);
      assertThrows(RuntimeException.class, () -> foldRewardAccount(c), c.name());
    }
  }

  /**
   * The transaction decoder refuses it in every era it reads a pool registration in, so a block
   * that carries it is refused.
   */
  @Test
  void theTransactionDecoderRefusesARewardAccountThatIsNoAccountAddress() {
    for (int header : NOT_ACCOUNT_HEADERS) {
      Case c = registration(header);
      assertThrows(RuntimeException.class, () -> wireRewardAccount(c, CONWAY), c.name() + " @11");
      assertThrows(RuntimeException.class, () -> wireRewardAccount(c, DIJKSTRA), c.name() + " @12");
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(c.body(), false),
          c.name() + " (Conway body)");
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(c.body(), true),
          c.name() + " (pre-Conway body)");
      assertThrows(
          RuntimeException.class, () -> ConwayBlockBody.decode(segments(c)), c.name() + " (block)");
    }
  }

  // ---- the valid neighbour ---------------------------------------------------------------------

  /** {@code e0}, {@code e1} (key) and {@code f0}, {@code f1} (script) are read as before. */
  @Test
  void anAccountAddressIsReadAsItsKeyOrScriptCredential() {
    Object[][] headers = {{0xe0, false}, {0xe1, false}, {0xf0, true}, {0xf1, true}};
    for (Object[] entry : headers) {
      int header = (int) entry[0];
      boolean script = (boolean) entry[1];
      Case c = registration(header);

      assertEquals(new Credential(script, filled(28, 0x5a)), foldRewardAccount(c), c.name());
      assertArrayEquals(account(header), wireRewardAccount(c, CONWAY), c.name() + " @11");
      assertArrayEquals(account(header), wireRewardAccount(c, DIJKSTRA), c.name() + " @12");
      ConwayTx.decodeBody(c.body(), true);
      assertTrue(ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded(), c.name());
    }
  }
}
