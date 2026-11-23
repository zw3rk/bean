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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.PULSER_WAITS_THROUGH;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.deregistration;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.key;
import static com.zw3rk.bean.ledger.conway.api.PreBabbageRewardChain.registration;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * GL6 (G6): a pre-Conway MIR certificate moves nothing at its transaction; the MIR rule of the next
 * epoch boundary pays it. The fold applied each MIR at its transaction: it debited the pot before
 * the reward update read it (mainnet's ITN MIR of epoch 208 left the treasury 356.1 G lovelace
 * short and the reserves as much over from epoch 209), credited unregistered targets, added where
 * protocol versions below 5 replace, and paid when the pot could not.
 *
 * <p>The rules, cardano-ledger {@code a8202cd7f3}, {@code eras/shelley/impl/src/Cardano/Ledger/
 * Shelley/Rules/}:
 *
 * <ul>
 *   <li>DELEG only accumulates a MIR certificate in the epoch's instantaneous rewards ({@code
 *       Deleg.hs:374-420}): below protocol major 5 its map replaces the earlier amounts of the same
 *       credentials ({@code Map.union credCoinMap' instantaneousRewards}, left-biased); from major
 *       5 ({@code hardforkAlonzoAllowMIRTransfer}) the amounts add ({@code Map.unionWith (<>)}) and
 *       a pot-to-pot transfer moves the epoch's deltas.
 *   <li>NEWEPOCH runs the MIR rule after the reward update and before EPOCH ({@code
 *       NewEpoch.hs:158-166}).
 *   <li>MIR pays only the credentials registered then ({@code Map.intersection accountsMap}); the
 *       available pots are the pots moved by the epoch's transfers; if both totals fit, each pot
 *       pays its total and the accounts are credited, else nothing moves, and either way the
 *       instantaneous rewards are emptied ({@code Mir.hs:97-158}).
 *   <li>Conway has no MIR rule: the boundary into Conway pays nothing of the last Babbage epoch's
 *       MIR ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/NewEpoch.hs}).
 * </ul>
 *
 * <p>The chain ({@link PreBabbageRewardChain}, no pools): a MIR in epoch 0 is paid by the first
 * block of epoch 1. An epoch with no block after slot {@value
 * PreBabbageRewardChain#PULSER_WAITS_THROUGH} has no reward update (HC18), so its boundary moves
 * the pots by the MIR alone.
 */
final class Regression_gl6_mir_is_paid_by_the_mir_rule_at_the_boundary {

  private static final Credential TARGET = key(0x31);
  private static final Credential OTHER = key(0x32);
  private static final Credential UNREGISTERED = key(0x33);
  private static final long ADA = 1_000_000L;

  /** {@code (6, [pot, {stake_credential => delta_coin}])}: 0 = reserves, 1 = treasury. */
  private static byte[] mir(boolean fromReserves, Map<Credential, Long> amounts) {
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeUInt(fromReserves ? 0 : 1)
            .writeMapHeader(amounts.size());
    amounts.forEach(
        (credential, coin) ->
            writer
                .writeArrayHeader(2)
                .writeUInt(credential.isScript() ? 1 : 0)
                .writeBytes(credential.hash())
                .writeInt(coin));
    return writer.toByteArray();
  }

  /** {@code (6, [pot, coin])}: move {@code coin} from the pot to the other one (from major 5). */
  private static byte[] transfer(boolean fromReserves, long coin) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(fromReserves ? 0 : 1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static Map<Credential, Long> amounts(Object... credentialAndCoin) {
    Map<Credential, Long> amounts = new LinkedHashMap<>();
    for (int i = 0; i < credentialAndCoin.length; i += 2) {
      amounts.put((Credential) credentialAndCoin[i], (Long) credentialAndCoin[i + 1]);
    }
    return amounts;
  }

  private static LedgerAccountingProvider.PotsView pots(PreBabbageRewardChain chain) {
    return chain.provider().state().pots().orElseThrow();
  }

  /** A chain at {@code major} with {@code TARGET} and {@code OTHER} registered in epoch 0. */
  private static PreBabbageRewardChain registered(int major) {
    PreBabbageRewardChain chain = new PreBabbageRewardChain(major);
    chain.block(0L, 10L, null, chain.tx(null, 0L, registration(TARGET), registration(OTHER)));
    return chain;
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /** The transaction that carries the certificate moves no pot and credits no account. */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {2, 5})
  void aMirCertificateMovesNothingAtItsTransaction(int major) {
    PreBabbageRewardChain chain = registered(major);
    LedgerAccountingProvider.PotsView before = pots(chain);

    chain.block(0L, 20L, null, chain.tx(null, 0L, mir(true, amounts(TARGET, 1_000 * ADA))));

    LedgerAccountingProvider.PotsView after = pots(chain);
    assertEquals(before.reserves(), after.reserves());
    assertEquals(before.treasury(), after.treasury());
    assertEquals(0L, chain.account(TARGET).rewards());
  }

  /**
   * The boundary credits the registered target and debits the reserves by its amount alone; the
   * amount of a credential registered at no time stays in the reserves.
   */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {2, 5})
  void theBoundaryPaysTheRegisteredTargetsOnly(int major) {
    PreBabbageRewardChain chain = registered(major);
    LedgerAccountingProvider.PotsView before = pots(chain);
    chain.block(
        0L,
        20L,
        null,
        chain.tx(null, 0L, mir(true, amounts(TARGET, 1_000 * ADA, UNREGISTERED, 500 * ADA))));

    chain.block(1L, 10L, null);

    LedgerAccountingProvider.PotsView after = pots(chain);
    assertEquals(1_000 * ADA, chain.account(TARGET).rewards());
    assertEquals(0L, chain.account(UNREGISTERED).rewards());
    assertFalse(chain.account(UNREGISTERED).registered());
    assertEquals(before.reserves() - 1_000 * ADA, after.reserves(), "the registered total only");
    assertEquals(before.treasury(), after.treasury());
  }

  /**
   * Registration is read at the boundary: a target that deregisters after its certificate is paid
   * nothing (the amount stays in the reserves), one that registers after its certificate is paid.
   */
  @Test
  void theMirRuleReadsTheRegistrationsAtTheBoundary() {
    PreBabbageRewardChain chain = registered(2);
    LedgerAccountingProvider.PotsView before = pots(chain);
    chain.block(
        0L,
        20L,
        null,
        chain.tx(null, 0L, mir(true, amounts(TARGET, 1_000 * ADA, UNREGISTERED, 500 * ADA))));
    chain.block(
        0L, 30L, null, chain.tx(null, 0L, deregistration(TARGET), registration(UNREGISTERED)));

    chain.block(1L, 10L, null);

    assertEquals(0L, chain.account(TARGET).rewards());
    assertEquals(500 * ADA, chain.account(UNREGISTERED).rewards());
    assertEquals(before.reserves() - 500 * ADA, pots(chain).reserves());
  }

  /**
   * Below major 5 a later certificate's amount for a credential replaces the earlier one; from 5
   * the amounts add.
   */
  @ParameterizedTest(name = "major {0}")
  @ValueSource(ints = {2, 3, 4, 5, 6})
  void aSecondCertificateForACredentialReplacesBelowMajor5AndAddsFrom5(int major) {
    PreBabbageRewardChain chain = registered(major);
    LedgerAccountingProvider.PotsView before = pots(chain);
    chain.block(
        0L,
        20L,
        null,
        chain.tx(null, 0L, mir(true, amounts(TARGET, 1_000 * ADA, OTHER, 7 * ADA))),
        chain.tx(null, 0L, mir(true, amounts(TARGET, 300 * ADA))));

    chain.block(1L, 10L, null);

    long target = major < 5 ? 300 * ADA : 1_300 * ADA;
    assertEquals(target, chain.account(TARGET).rewards());
    assertEquals(7 * ADA, chain.account(OTHER).rewards(), "an amount no later one names stays");
    assertEquals(before.reserves() - target - 7 * ADA, pots(chain).reserves());
  }

  /**
   * The reward update reads the reserves before the MIR: with a MIR of a billion ada in the epoch,
   * the boundary's reward update moves the treasury exactly as the twin chain's without it.
   */
  @Test
  void theRewardUpdateReadsTheReservesBeforeTheMir() {
    long billion = 1_000_000_000L * ADA;
    PreBabbageRewardChain paid = registered(2);
    paid.block(0L, 20L, null, paid.tx(null, 0L, mir(true, amounts(TARGET, billion))));
    paid.block(0L, PULSER_WAITS_THROUGH + 1L, null);
    paid.block(1L, 10L, null);
    PreBabbageRewardChain twin = registered(2);
    twin.block(0L, 20L, null, twin.tx(null, 0L));
    twin.block(0L, PULSER_WAITS_THROUGH + 1L, null);
    twin.block(1L, 10L, null);

    assertTrue(pots(twin).treasury() > 0L, "the twin's boundary applied a reward update");
    assertEquals(pots(twin).treasury(), pots(paid).treasury());
    assertEquals(pots(twin).reserves() - billion, pots(paid).reserves());
    assertEquals(billion, paid.account(TARGET).rewards());
  }

  /**
   * A MIR that fit the reserves at its certificate but not after the boundary's reward update moves
   * nothing at all: not the transfer, not the treasury's half that fits; the instantaneous rewards
   * are emptied all the same. (At the certificates each fit: the reserves less the first MIR leave
   * one ada, half of which moves to the empty treasury, which pays it out.)
   */
  @Test
  void whenAPotCannotPayNothingMoves() {
    PreBabbageRewardChain unpaid = registered(5);
    long reserves = pots(unpaid).reserves();
    unpaid.block(
        0L,
        20L,
        null,
        unpaid.tx(null, 0L, mir(true, amounts(TARGET, reserves - ADA))),
        unpaid.tx(null, 0L, transfer(true, ADA / 2)),
        unpaid.tx(null, 0L, mir(false, amounts(OTHER, ADA / 2))));
    unpaid.block(0L, PULSER_WAITS_THROUGH + 1L, null);
    unpaid.block(1L, 10L, null);
    PreBabbageRewardChain twin = registered(5);
    twin.block(0L, 20L, null, twin.tx(null, 0L), twin.tx(null, 0L), twin.tx(null, 0L));
    twin.block(0L, PULSER_WAITS_THROUGH + 1L, null);
    twin.block(1L, 10L, null);

    assertTrue(
        pots(twin).reserves() < reserves - ADA, "the reward update took more than the margin");
    assertTrue(pots(twin).treasury() > ADA / 2, "the treasury half alone would fit");
    assertEquals(0L, unpaid.account(TARGET).rewards());
    assertEquals(0L, unpaid.account(OTHER).rewards());
    assertEquals(pots(twin), pots(unpaid));

    unpaid.block(2L, 10L, null);
    twin.block(2L, 10L, null);
    assertEquals(0L, unpaid.account(TARGET).rewards(), "nothing is left to pay later");
    assertEquals(pots(twin), pots(unpaid));
  }

  /**
   * From major 5 the treasury pays its MIR at the boundary and a pot-to-pot transfer moves the
   * epoch's deltas: the treasury pays the target from what the transfer brought.
   */
  @Test
  void aTransferAndATreasuryMirMoveAtTheBoundary() {
    long moved = 2_000 * ADA;
    PreBabbageRewardChain chain = registered(5);
    LedgerAccountingProvider.PotsView before = pots(chain);
    assertEquals(0L, before.treasury(), "an empty treasury: only the transfer can pay");
    chain.block(
        0L,
        20L,
        null,
        chain.tx(null, 0L, transfer(true, moved)),
        chain.tx(null, 0L, mir(false, amounts(TARGET, 500 * ADA))));
    assertEquals(before.treasury(), pots(chain).treasury(), "nothing at the transaction");

    chain.block(1L, 10L, null);

    assertEquals(500 * ADA, chain.account(TARGET).rewards());
    assertEquals(moved - 500 * ADA, pots(chain).treasury());
    assertEquals(before.reserves() - moved, pots(chain).reserves());
  }

  /** The boundary into Conway pays nothing of a MIR of the last Babbage epoch. */
  @Test
  void theBoundaryIntoConwayDropsTheLastBabbageEpochsMir() {
    PreBabbageRewardChain dropped = steppingToConway(4);
    PreBabbageRewardChain twin = steppingToConway(-1);

    assertEquals("CONWAY", dropped.provider().state().era());
    assertEquals(0L, dropped.account(TARGET).rewards());
    assertEquals(pots(twin), pots(dropped));
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** A MIR of the last Alonzo epoch is paid at the boundary into Babbage. */
  @Test
  void theBoundaryIntoBabbagePaysTheLastAlonzoEpochsMir() {
    PreBabbageRewardChain paid = steppingToConway(3);
    PreBabbageRewardChain twin = steppingToConway(-1);

    assertEquals(1_000 * ADA, paid.account(TARGET).rewards());
    assertEquals(pots(twin).reserves() - 1_000 * ADA, pots(paid).reserves());
    assertEquals(pots(twin).treasury(), pots(paid).treasury());
  }

  /** An epoch without a MIR certificate: the boundary moves no pot. */
  @Test
  void anEpochWithoutAMirMovesNoPot() {
    PreBabbageRewardChain chain = registered(2);
    LedgerAccountingProvider.PotsView before = pots(chain);

    chain.block(1L, 10L, null);

    assertEquals(before.reserves(), pots(chain).reserves());
    assertEquals(before.treasury(), pots(chain).treasury());
    assertEquals(0L, chain.account(TARGET).rewards());
  }

  /**
   * One block per epoch from a genesis of major 9, stepping through majors 2, 3, 4, 5 and 7, then
   * Conway at epoch 5; {@code TARGET} registers in epoch 0, and the block of epoch {@code mirEpoch}
   * (none when negative) carries a MIR of 1000 ada to it from the reserves.
   */
  private static PreBabbageRewardChain steppingToConway(int mirEpoch) {
    int[] majors = {2, 3, 4, 5, 7, 9};
    PreBabbageRewardChain chain = new PreBabbageRewardChain(9);
    for (int epoch = 0; epoch < majors.length; epoch++) {
      byte[] body =
          epoch == 0
              ? chain.tx(null, 0L, registration(TARGET))
              : epoch == mirEpoch
                  ? chain.tx(null, 0L, mir(true, amounts(TARGET, 1_000 * ADA)))
                  : chain.tx(null, 0L);
      if (epoch == majors.length - 1) {
        chain.blockAt(majors[epoch], epoch, 10L, null);
      } else {
        chain.blockAt(majors[epoch], epoch, 10L, null, body);
      }
    }
    return chain;
  }
}
