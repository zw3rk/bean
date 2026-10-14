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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>Q17</b>): the source pot of a pre-Conway move-instantaneous-rewards
 * certificate is the reserves (0) or the treasury (1), and nothing else.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: a {@code MIRCert} is {@code
 * decodeRecordNamed "MIRCert" (const 2) (MIRCert <$> decCBOR <*> decCBOR)} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:376-378}), and its pot is
 *
 * <pre>{@code
 * instance DecCBOR MIRPot where                                  -- TxCert.hs:325-330
 *   decCBOR = decodeWord >>= \case
 *     0 -> pure ReservesMIR
 *     1 -> pure TreasuryMIR
 *     k -> invalidKey k
 * }</pre>
 *
 * so any other word fails the decode of the transaction, and its block. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same decoder ({@code TxCert.hs:324-329, :375-377}).
 *
 * <p>The defect: both readers took every pot but 0 for the treasury. The stake fold built a
 * treasury move from a pot of 2 or more and applied it; the transaction decoder skipped the
 * certificate's fields, so the transaction stayed decoded in a pre-Conway block.
 */
final class Regression_q17_mir_source_pot_is_reserves_or_treasury {

  /** Pots no node decodes: 2, 3, 23, 24 (the first one-byte argument) and the largest word. */
  private static final long[] NOT_A_POT = {2L, 3L, 23L, 24L, -1L};

  private static final byte[] CREDENTIAL = cat(hex("8200581c"), TailFieldFixtures.filled(28, 0xaa));

  /** {@code [6, [pot, {credential => 1000}]]}: a MIR to one reward account. */
  private static byte[] toRewards(long pot) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(6).writeArrayHeader(2);
    w.writeUInt(pot).writeMapHeader(1).writeEncoded(CREDENTIAL).writeUInt(1_000L);
    return w.toByteArray();
  }

  /** {@code [6, [pot, 1000]]}: a MIR to the other pot. */
  private static byte[] crossPot(long pot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(pot)
        .writeUInt(1_000L)
        .toByteArray();
  }

  /** {@code {0: [], 1: [], 2: 0, 4: [certificate]}}. */
  private static byte[] body(byte[] certificate) {
    return TailFieldFixtures.cert(certificate);
  }

  /** The four segments of a one-transaction Alonzo or Babbage block. */
  private static List<byte[]> segments(byte[] body) {
    return List.of(cat(hex("81"), body), hex("81a0"), hex("a0"), hex("80"));
  }

  // ---- fails before the fix --------------------------------------------------------------------

  /** The stake fold took such a pot for the treasury, and applied the move. */
  @Test
  void theStakeFoldRefusesASourcePotThatIsNeitherReservesNorTreasury() {
    for (long pot : NOT_A_POT) {
      String name = "pot " + Long.toUnsignedString(pot);
      assertThrows(
          RuntimeException.class,
          () -> StakeDelegationCerts.fromTxBody(body(toRewards(pot))),
          name + " to rewards");
      assertThrows(
          RuntimeException.class,
          () -> StakeDelegationCerts.fromTxBody(body(crossPot(pot))),
          name + " to the other pot");
    }
  }

  /** The pre-Conway transaction decoder skipped the pot, so the block stood. */
  @Test
  void thePreConwayTransactionDecoderRefusesSuchAPot() {
    for (long pot : NOT_A_POT) {
      String name = "pot " + Long.toUnsignedString(pot);
      for (byte[] certificate : List.of(toRewards(pot), crossPot(pot))) {
        assertThrows(
            RuntimeException.class, () -> ConwayTx.decodeBody(body(certificate), true), name);
        assertThrows(
            RuntimeException.class,
            () -> ConwayBlockBody.decode(segments(body(certificate)), true),
            name + " (block)");
      }
    }
  }

  // ---- the valid neighbour ---------------------------------------------------------------------

  /** Pot 0 draws on the reserves, pot 1 on the treasury, in both readers and in a block. */
  @Test
  void theReservesAndTheTreasuryAreReadAsBefore() {
    for (long pot : new long[] {0L, 1L}) {
      MirMove rewards = StakeDelegationCerts.fromTxBody(body(toRewards(pot))).mirMoves().getFirst();
      assertEquals(pot == 0L, rewards.fromReserves(), "pot " + pot);
      assertEquals(1_000L, rewards.rewardDeltas().values().iterator().next());
      MirMove other = StakeDelegationCerts.fromTxBody(body(crossPot(pot))).mirMoves().getFirst();
      assertEquals(pot == 0L, other.fromReserves(), "pot " + pot);
      assertEquals(1_000L, other.crossPotCoin().getAsLong());
      for (byte[] certificate : List.of(toRewards(pot), crossPot(pot))) {
        ConwayTx.decodeBody(body(certificate), true);
        assertTrue(
            ConwayBlockBody.decode(segments(body(certificate)), true)
                .transactions()
                .getFirst()
                .decoded(),
            "pot " + pot + " (block)");
      }
    }
  }

  /** In Conway the certificate is gone whatever its pot. */
  @Test
  void conwayStillRefusesTheCertificate() {
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body(toRewards(0L)), false));
  }
}
