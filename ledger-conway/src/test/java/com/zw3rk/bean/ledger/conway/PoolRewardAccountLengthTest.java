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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * N8: the reward account of a pool registration is exactly 29 bytes, in the stake fold and in the
 * transaction decoder.
 *
 * <p>The field is an {@code AccountAddress} ({@code sppAccountAddress}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:460, :706} at cardano-ledger
 * {@code a8202cd7f3}), decoded from a byte string by {@code decodeAccountAddressT} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:913-916, :938-955}): one header byte, a
 * 28-byte hash ({@code decodeKeyHash} / {@code decodeScriptHash}), then
 *
 * <pre>{@code
 * ensureBufIsConsumed "AccountAddress" buf                                     -- :953
 * }</pre>
 *
 * which fails on {@code "Left over bytes"} ({@code Address.hs:678-692}). A shorter string fails the
 * hash read. The decoder has no lenient form at any decoder version: the lenient reads of {@code
 * Address.hs:462-500} are of an {@code Addr} only. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same decoder ({@code StakePool.hs:427, :559}, {@code
 * Address.hs:906-909, :931-948}).
 *
 * <p>The defect: the stake fold's reader copied bytes 1 to 28 of the string and never looked at its
 * length, so a longer account was stored as the credential of its first 29 bytes, and that
 * credential was later paid the pool's leader reward. The transaction decoder kept the string
 * whatever its length, so the registration was admitted and stayed decoded in a block.
 *
 * <p>Every input is hand-built from the rule's shape.
 */
final class PoolRewardAccountLengthTest {

  /** A reward account of {@code length} bytes: {@code header}, then bytes of {@code 0x5a}. */
  private static byte[] account(int header, int length) {
    byte[] account = filled(length, 0x5a);
    if (length > 0) {
      account[0] = (byte) header;
    }
    return account;
  }

  /** {@code [3, operator, vrf, pledge, cost, margin, reward_account, owners, relays, nil]}. */
  private static Case registration(String name, byte[] rewardAccount) {
    byte[] certificate =
        cat(
            hex("8a03"),
            h(28),
            h(32),
            hex("0000d81e820102"),
            bstr(rewardAccount),
            hex("80"),
            hex("80"),
            hex("f6"));
    return new Case(name, "hand-built", TailFieldFixtures.cert(certificate), hex("a0"));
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

  // ---- the defect: a reward account that is not 29 bytes ----------------------------------------

  @Test
  @DisplayName("(-) N8: the stake fold refuses a pool reward account longer than 29 bytes")
  void theFoldRefusesAnOverlongRewardAccount() {
    for (int length : new int[] {30, 57, 64}) {
      Case c = registration("reward account of " + length + " bytes", account(0xe1, length));
      assertThrows(
          RuntimeException.class,
          () -> foldRewardAccount(c),
          length + " bytes: Address.hs:953 leaves no byte over");
    }
  }

  @Test
  @DisplayName("(-) N8: the stake fold refuses a pool reward account shorter than 29 bytes")
  void theFoldRefusesAShortRewardAccount() {
    for (int length : new int[] {0, 1, 28}) {
      Case c = registration("reward account of " + length + " bytes", account(0xe1, length));
      assertThrows(RuntimeException.class, () -> foldRewardAccount(c), length + " bytes");
    }
  }

  @Test
  @DisplayName("(-) N8: the transaction decoder refuses a pool reward account that is not 29 bytes")
  void theTransactionDecoderRefusesARewardAccountOfTheWrongLength() {
    for (int length : new int[] {0, 1, 28, 30, 57, 64}) {
      Case c = registration("reward account of " + length + " bytes", account(0xe1, length));
      assertThrows(
          RuntimeException.class, () -> wireRewardAccount(c, CONWAY), length + " bytes (wire, 11)");
      assertThrows(
          RuntimeException.class,
          () -> wireRewardAccount(c, DIJKSTRA),
          length + " bytes (wire, 12)");
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeBody(c.body(), false),
          length + " bytes (the body re-read of the stake fold)");
      assertFalse(decodedInABlock(c), length + " bytes (block)");
    }
  }

  /** Whether a fetched block keeps the transaction decoded, so that the fold would apply it. */
  private static boolean decodedInABlock(Case c) {
    try {
      return ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded();
    } catch (RuntimeException blockRefused) {
      return false;
    }
  }

  // ---- the valid neighbour ----------------------------------------------------------------------

  @Test
  @DisplayName("(+) a 29-byte pool reward account is read as its key or script credential")
  void aRewardAccountOf29BytesStillDecodes() {
    Object[][] headers = {{0xe0, false}, {0xe1, false}, {0xf0, true}, {0xf1, true}};
    for (Object[] entry : headers) {
      int header = (int) entry[0];
      boolean script = (boolean) entry[1];
      byte[] account = account(header, 29);
      Case c = registration("reward account with header " + Integer.toHexString(header), account);

      assertEquals(
          new Credential(script, filled(28, 0x5a)),
          foldRewardAccount(c),
          "the fold, header " + Integer.toHexString(header));
      assertArrayEquals(account, wireRewardAccount(c, CONWAY), "the wire at protocol major 11");
      assertArrayEquals(account, wireRewardAccount(c, DIJKSTRA), "the wire at protocol major 12");
      assertTrue(
          ConwayBlockBody.decode(segments(c)).transactions().get(0).decoded(),
          "a fetched block keeps the transaction decoded");
    }
  }
}
