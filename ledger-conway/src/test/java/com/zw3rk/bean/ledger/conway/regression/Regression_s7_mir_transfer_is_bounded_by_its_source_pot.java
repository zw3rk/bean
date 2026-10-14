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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.MirMove;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * S7: a pre-Conway move-instantaneous-rewards certificate that sends a coin to the other pot is
 * bounded by the pot it draws from.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Deleg.hs:401-406} (the same text at {@code
 * :366-371} in {@code cardano-ledger-conway-1.22.1.0}, which the relays run):
 *
 * <pre>
 *   SendToOppositePotMIR coin -&gt;
 *     if hardforkAlonzoAllowMIRTransfer pv
 *       then do
 *         let available = availableAfterMIR targetPot chainAccountState (dsIRewards ds)
 *         coin &gt;= mempty ?! MIRNegativeTransfer targetPot coin
 *         coin &lt;= available ?! InsufficientForTransferDELEG targetPot (Mismatch coin available)
 * </pre>
 *
 * <p>The coin decodes as a {@code Word64} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-109}; {@code :106-107} in the relays'
 * tag, through {@code MIRTarget}'s {@code SendToOppositePotMIR <$> decCBOR}, {@code
 * Shelley/TxCert.hs:347-353}; {@code :346-352}), so a coin of {@code 2^63} or more is read, by the
 * node and by bean, and the certificate is refused by the rule: no pot holds that much. {@code
 * availableAfterMIR} ({@code Shelley/LedgerState/NewEpochState.hs:37-41} in both trees) is the pot
 * with the epoch's earlier transfers and distributions taken off, which is the pot bean holds,
 * because bean applies each MIR when it folds it.
 *
 * <p>Before the fix bean carried the coin in a {@code long}, where {@code 2^63} is {@code
 * Long.MIN_VALUE}, and added it to one pot and subtracted it from the other with no comparison:
 * both pots were stored as wrapped values. A coin below {@code 2^63} and above the source pot left
 * that pot negative.
 */
final class Regression_s7_mir_transfer_is_bounded_by_its_source_pot {

  private static final long TREASURY = 50_000L;
  private static final long RESERVES = 1_000_000L;
  private static final long FEES = 7L;

  /** {@code [ [6, [0, 2^63]] ]}: one MIR certificate, from the reserves (0), the bare coin 2^63. */
  private static final byte[] RESERVES_TO_TREASURY_2_TO_63 =
      HexFormat.of().parseHex("818206" + "8200" + "1b8000000000000000");

  /** {@code [ [6, [1, 2^64 - 1]] ]}: from the treasury (1), the largest coin the wire holds. */
  private static final byte[] TREASURY_TO_RESERVES_WORD64_MAX =
      HexFormat.of().parseHex("818206" + "8201" + "1bffffffffffffffff");

  // ---- refused: the coin exceeds the pot it is drawn from -----------------------------------

  @Test
  void aTransferOf2To63NeverWrapsThePots() {
    // The defect as reported, whatever the fold does with the certificate: the pots are never the
    // sum and the difference of the pot and Long.MIN_VALUE.
    LedgerState ledger = seeded();
    try {
      ledger.applyStakeCerts(decode(RESERVES_TO_TREASURY_2_TO_63));
    } catch (IllegalStateException refused) {
      // the rule's refusal; the pots are asserted either way
    }
    assertPots(ledger, TREASURY, RESERVES, "2^63 lovelace cannot leave reserves of 1,000,000");
  }

  @Test
  void aTransferOf2To63FromTheReservesIsRefusedAndThePotsStay() {
    LedgerState ledger = seeded();
    TxStakeCerts certs = decode(RESERVES_TO_TREASURY_2_TO_63);

    assertThrows(
        IllegalStateException.class,
        () -> ledger.applyStakeCerts(certs),
        "coin <= available ?! InsufficientForTransferDELEG (Deleg.hs:406): 2^63 lovelace is more"
            + " than the reserves hold");
    assertPots(ledger, TREASURY, RESERVES, "a refused transfer moves nothing");
  }

  @Test
  void aTransferOfTheLargestWord64FromTheTreasuryIsRefusedAndThePotsStay() {
    LedgerState ledger = seeded();
    TxStakeCerts certs = decode(TREASURY_TO_RESERVES_WORD64_MAX);

    assertThrows(
        IllegalStateException.class,
        () -> ledger.applyStakeCerts(certs),
        "2^64 - 1 lovelace is more than the treasury holds");
    assertPots(ledger, TREASURY, RESERVES, "a refused transfer moves nothing");
  }

  @Test
  void aTransferOfOneLovelaceMoreThanTheSourcePotIsRefused() {
    LedgerState fromReserves = seeded();
    assertThrows(
        IllegalStateException.class,
        () -> fromReserves.applyMir(MirMove.crossPot(true, RESERVES + 1)),
        "reserves + 1 > available");
    assertPots(fromReserves, TREASURY, RESERVES, "a refused transfer moves nothing");

    LedgerState fromTreasury = seeded();
    assertThrows(
        IllegalStateException.class,
        () -> fromTreasury.applyMir(MirMove.crossPot(false, TREASURY + 1)),
        "treasury + 1 > available");
    assertPots(fromTreasury, TREASURY, RESERVES, "a refused transfer moves nothing");
  }

  @Test
  void aRefusedTransferInsideABlockLeavesTheBlockToItsRollback() {
    // The fold of a followed block is framed; the refusal reaches the caller, whose rollback of
    // the frame also takes back what the block did before the certificate.
    LedgerState ledger = seeded();
    ledger.enableJournal(8);
    LedgerPoint point = new LedgerPoint(100L, new byte[32]);
    ledger.beginBlock(point);
    ledger.applyMir(MirMove.crossPot(true, 10_000L)); // an earlier, valid transfer of the block
    assertThrows(
        IllegalStateException.class,
        () -> ledger.applyStakeCerts(decode(RESERVES_TO_TREASURY_2_TO_63)));
    assertPots(ledger, TREASURY + 10_000L, RESERVES - 10_000L, "only the valid transfer applied");
    ledger.rollbackTo(point);
    assertPots(ledger, TREASURY, RESERVES, "the frame's rollback restores the pots");
  }

  // ---- kept: the valid neighbours -----------------------------------------------------------

  @Test
  void aTransferOfAnOrdinaryCoinStillMovesExactlyThatCoin() {
    LedgerState ledger = seeded();
    ledger.applyMir(MirMove.crossPot(true, 10_000L)); // reserves -> treasury
    assertPots(ledger, TREASURY + 10_000L, RESERVES - 10_000L, "reserves -> treasury");
    ledger.applyMir(MirMove.crossPot(false, 60_000L)); // treasury -> reserves, all it now holds
    assertPots(ledger, 0L, RESERVES + 50_000L, "treasury -> reserves");
  }

  @Test
  void aTransferOfExactlyTheSourcePotIsAccepted() {
    // coin <= available: equality passes (Deleg.hs:406).
    LedgerState ledger = seeded();
    ledger.applyMir(MirMove.crossPot(true, RESERVES));
    assertPots(ledger, TREASURY + RESERVES, 0L, "the whole of the reserves moved");
  }

  @Test
  void aSecondTransferIsBoundedByWhatTheFirstLeft() {
    // availableAfterMIR counts the epoch's earlier transfers (NewEpochState.hs:37-41): after
    // 990,000 of the 1,000,000 left the reserves, 10,001 more is refused and 10,000 is not.
    LedgerState ledger = seeded();
    ledger.applyMir(MirMove.crossPot(true, 990_000L));
    assertThrows(
        IllegalStateException.class, () -> ledger.applyMir(MirMove.crossPot(true, 10_001L)));
    ledger.applyMir(MirMove.crossPot(true, 10_000L));
    assertPots(ledger, TREASURY + RESERVES, 0L, "both valid transfers applied, in full");
  }

  @Test
  void theCoinStillDecodesAsTheWord64ItIs() {
    // The decoder is not what refuses: a Coin is a Word64 on the wire (Coin.hs:108-109).
    MirMove move = decode(RESERVES_TO_TREASURY_2_TO_63).mirMoves().get(0);
    assertTrue(move.isCrossPot(), "a bare coin is a transfer to the other pot");
    assertTrue(move.fromReserves(), "pot 0 is the reserves");
    assertEquals(
        "9223372036854775808",
        Long.toUnsignedString(move.crossPotCoin().getAsLong()),
        "the 64 bits of the coin, unsigned");
  }

  @Test
  void anUnseededLedgerStillIgnoresATransfer() {
    // No pots, no pot to compare with: the fold has always been a no-op there, and stays one.
    LedgerState ledger = new LedgerState();
    ledger.applyStakeCerts(decode(RESERVES_TO_TREASURY_2_TO_63));
    assertTrue(ledger.pots().isEmpty(), "pots stay unseeded");
  }

  // ---- harness ------------------------------------------------------------------------------

  private static LedgerState seeded() {
    LedgerState ledger = new LedgerState();
    ledger.seedPots(new Pots(TREASURY, RESERVES, FEES));
    return ledger;
  }

  private static TxStakeCerts decode(byte[] certificates) {
    return StakeDelegationCerts.decodeCertificates(
        new CborReader(MemorySegment.ofArray(certificates)));
  }

  private static void assertPots(LedgerState ledger, long treasury, long reserves, String why) {
    Pots pots = ledger.pots().orElseThrow();
    assertEquals(treasury, pots.treasury(), "treasury: " + why);
    assertEquals(reserves, pots.reserves(), "reserves: " + why);
    assertEquals(FEES, pots.fees(), "fees are not part of a transfer");
  }
}
