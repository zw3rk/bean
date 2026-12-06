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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The indexer folds a Dijkstra transaction through its levels (TODO "Indexer Dijkstra" slices):
 * a {@code sub_transactions} hierarchy, with every level's withdrawals reaching {@code
 * withdrawals()} once and the fee taken once; {@code direct_deposits} paid into registered
 * accounts only; and the fold's Leios generation pinned at construction instead of read from the
 * process on every block. The level projection is the same seam the node folds with; the stub below
 * stands in for the {@code ledger-dijkstra} implementation, which this module cannot depend on.
 */
final class Regression_indexer_dijkstra_levels {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long POOL_DEPOSIT = 500_000_000L;
  private static final long BASE_STAKE = 100L;
  private static final long SEED_EPOCH = 42L;
  private static final long RETIRE_EPOCH = 43L;
  private static final long FEE = 10L;
  private static final long SUB_FEE_FIELD = 7L; // a sub level's fee field is meaningless
  private static final long BALANCE = 50L;
  private static final long WITHDRAWN = 30L;
  private static final long DEPOSITED = 11L;

  private static final byte[] RETIRING = filled(28, 0xD0);
  private static final byte[] KEEPER = filled(28, 0xD1);
  private static final byte[] FUNDING_TX = bytes(32, 0x19);
  private static final byte[] DELEGATOR_ACCOUNT = rewardAccount(0x96);
  private static final byte[] UNREGISTERED_ACCOUNT = rewardAccount(0xAA);

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
  }

  /** The hierarchy: a sub level that withdraws, then a parent spending the sub's output. */
  private record Hierarchy(byte[] marker, byte[] subRaw, byte[] parentRaw, TxLevelProjection stub) {}

  private static Hierarchy hierarchy(boolean withDirectDeposits) {
    byte[] subRaw =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(FUNDING_TX)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(baseAddress(0x96))
            .writeUInt(BASE_STAKE + WITHDRAWN)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(DELEGATOR_ACCOUNT)
            .writeUInt(WITHDRAWN)
            .toByteArray();
    byte[] subId = Blake2b.hash256(subRaw);
    byte[] parentRaw =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(subId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(baseAddress(0x96))
            .writeUInt(BASE_STAKE + WITHDRAWN - FEE)
            .writeUInt(2)
            .writeUInt(FEE)
            .toByteArray();
    Transaction sub = ConwayTx.decodeBody(subRaw, false, ConwayTx.BodyLevel.SUB_TRANSACTION);
    sub = withFee(sub, SUB_FEE_FIELD, List.of());
    Transaction parent = ConwayTx.decodeBody(parentRaw);
    if (withDirectDeposits) {
      parent =
          withFee(
              parent,
              parent.fee(),
              List.of(
                  new Transaction.DirectDeposit(DELEGATOR_ACCOUNT, DEPOSITED),
                  new Transaction.DirectDeposit(UNREGISTERED_ACCOUNT, DEPOSITED)));
    }
    List<TxLevelProjection.TxLevel> levels =
        List.of(
            new TxLevelProjection.TxLevel(sub.txId(), subRaw, sub, List.of(), false),
            new TxLevelProjection.TxLevel(parent.txId(), parentRaw, parent, List.of(), true));
    byte[] marker = new CborWriter().writeMapHeader(1).writeUInt(23).writeArrayHeader(0).toByteArray();
    TxLevelProjection stub =
        new TxLevelProjection() {
          @Override
          public boolean isHierarchy(byte[] rawBody) {
            return Arrays.equals(rawBody, marker);
          }

          @Override
          public List<TxLevel> levelsOf(byte[] rawBody) {
            return levels;
          }
        };
    return new Hierarchy(marker, subRaw, parentRaw, stub);
  }

  private static Transaction withFee(
      Transaction t, long fee, List<Transaction.DirectDeposit> deposits) {
    return new Transaction(
        t.txId(),
        t.inputs(),
        t.outputs(),
        fee,
        t.withdrawals(),
        t.donation(),
        t.certificates(),
        t.collateral(),
        t.requiredSigners(),
        t.validityInterval(),
        t.mint(),
        t.referenceInputs(),
        t.networkId(),
        t.currentTreasuryValue(),
        t.requiredKeyWitnesses(),
        t.withdrawalEntries(),
        t.requiredScriptWitnesses(),
        t.hasGovernanceActions(),
        t.governance(),
        t.currentTreasuryValuePresent(),
        deposits);
  }

  private static LedgerAccountingProvider.BlockTransaction blockTx(Hierarchy h) {
    return new LedgerAccountingProvider.BodyTransaction(
        h.marker(), true, LedgerStateEventProjection.BodyFormat.CONWAY);
  }

  private static long rewards(LedgerAccountingProvider provider, byte[] hash) {
    return provider.account(new LedgerStateEventProjection.Credential(false, hash)).rewards();
  }

  /**
   * + A hierarchy whose level 2 (the sub) withdraws: the withdrawal reaches {@code withdrawals()}
   * once, the sub's views carry the sub's own id, the account is debited once, and the fee is the
   * parent's alone.
   */
  @Test
  @DisplayName("a sub level's withdrawal reaches withdrawals() once; the fee is the parent's")
  void subLevelWithdrawalIsFoldedOnce() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Hierarchy h = hierarchy(false);
    TxLevelProjection.arm(h.stub());
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    LedgerAccountingProvider.ApplyResult applied =
        provider.apply(dijkstraBlock(RETIRE_EPOCH, List.of()), List.of(), List.of(blockTx(h)));

    assertEquals(1, applied.withdrawals().size(), "the sub level's withdrawal, once");
    assertEquals(WITHDRAWN, applied.withdrawals().getFirst().amount());
    assertEquals(
        new LedgerStateEventProjection.Credential(false, filled(28, 0x96)),
        applied.withdrawals().getFirst().credential());
    assertEquals(2, applied.transactions().size(), "one view per level");
    assertTrue(
        Arrays.equals(Blake2b.hash256(h.subRaw()), applied.transactions().get(0).txId()),
        "the sub view carries the sub body's own id");
    assertTrue(Arrays.equals(Blake2b.hash256(h.parentRaw()), applied.transactions().get(1).txId()));
    // The boundary the block opens retires RETIRING, whose reward account is this one: its deposit
    // refund (POOL_DEPOSIT) is credited on top of what the levels left.
    assertEquals(BALANCE - WITHDRAWN + POOL_DEPOSIT, rewards(provider, filled(28, 0x96)));
    assertEquals(
        FEE,
        applied.boundaries().getLast().completedEpoch().pots().fees(),
        "the parent's fee once; the sub level's fee field (" + SUB_FEE_FIELD + ") is not taken");
    assertEquals(
        1L,
        applied.boundaries().getLast().completedEpoch().transactions(),
        "one transaction, however many levels");
  }

  /** + direct_deposits are paid into a registered account and not into an unregistered one. */
  @Test
  @DisplayName("direct deposits credit a registered account only")
  void directDepositsCreditRegisteredAccountsOnly() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Hierarchy h = hierarchy(true);
    TxLevelProjection.arm(h.stub());
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    provider.apply(dijkstraBlock(RETIRE_EPOCH, List.of()), List.of(), List.of(blockTx(h)));

    assertEquals(
        BALANCE - WITHDRAWN + DEPOSITED + POOL_DEPOSIT, rewards(provider, filled(28, 0x96)));
    assertEquals(0L, rewards(provider, filled(28, 0xAA)), "unregistered: upstream credits none");
  }

  /** - With the Conway identity projection a Dijkstra body with levels is still refused. */
  @Test
  @DisplayName("without a level projection a hierarchy is refused, state untouched")
  void conwayProjectionRefusesAHierarchy() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Hierarchy h = hierarchy(false);
    LedgerAccountingProvider provider = providerAtSeedEpoch(); // pins CONWAY: no stub armed
    LedgerAccountingProvider.StateView before = provider.state();

    assertThrows(
        RuntimeException.class,
        () ->
            provider.apply(dijkstraBlock(RETIRE_EPOCH, List.of()), List.of(), List.of(blockTx(h))));
    assertEquals(before, provider.state());
  }

  /**
   * CN35: a phase-2-invalid hierarchy is folded (no refusal): the parent alone takes the collateral
   * arm and the sub level is checked but unapplied (Dijkstra {@code SubUtxo.hs:264-265}), so its
   * withdrawal is neither debited nor reported. Replaces the earlier test that pinned the refusal.
   */
  @Test
  @DisplayName("CN35: a phase-2-invalid hierarchy folds the parent alone, sub levels unapplied")
  void invalidHierarchyFoldsTheParentAlone() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Hierarchy h = hierarchy(false);
    TxLevelProjection.arm(h.stub());
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    LedgerAccountingProvider.ApplyResult applied =
        provider.apply(
            dijkstraBlock(RETIRE_EPOCH, List.of()),
            List.of(),
            List.of(
                new LedgerAccountingProvider.BodyTransaction(
                    h.marker(), false, LedgerStateEventProjection.BodyFormat.CONWAY)));

    assertTrue(applied.withdrawals().isEmpty(), "the unapplied sub level withdraws nothing");
    assertEquals(
        BALANCE + POOL_DEPOSIT,
        rewards(provider, filled(28, 0x96)),
        "the sub level's withdrawal of " + WITHDRAWN + " is not debited");
  }

  /** (+) The valid hierarchy still folds both levels (the CN35 change leaves it alone). */
  @Test
  @DisplayName("CN35: a valid hierarchy still folds every level")
  void validHierarchyStillFoldsEveryLevel() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    Hierarchy h = hierarchy(false);
    TxLevelProjection.arm(h.stub());
    LedgerAccountingProvider provider = providerAtSeedEpoch();

    LedgerAccountingProvider.ApplyResult applied =
        provider.apply(dijkstraBlock(RETIRE_EPOCH, List.of()), List.of(), List.of(blockTx(h)));

    assertEquals(2, applied.transactions().size());
    assertEquals(1, applied.withdrawals().size());
  }

  /** - A projection armed while the provider's generation is NONE is refused, not folded as Conway. */
  @Test
  @DisplayName("levels under a pre-W42 generation are refused")
  void levelsNeedTheW42Generation() {
    Hierarchy h = hierarchy(false);
    TxLevelProjection.arm(h.stub());
    LedgerAccountingProvider provider = providerAtSeedEpoch(); // nothing armed: NONE
    LedgerAccountingProvider.StateView before = provider.state();

    assertThrows(
        IllegalStateException.class,
        () ->
            provider.apply(dijkstraBlock(RETIRE_EPOCH, List.of()), List.of(), List.of(blockTx(h))));
    assertEquals(before, provider.state());
  }

  /**
   * + The Dijkstra order follows the generation the provider was built with: a provider built under
   * W42 keeps Dijkstra's order after the process disarms. It used to read the process-wide value on
   * every block.
   */
  @Test
  @DisplayName("built under W42, the provider keeps Dijkstra's order after the process disarms")
  void generationIsPinnedAtConstruction() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerAccountingProvider provider = providerAtSeedEpoch();
    LeiosPrototype.resetForTesting();

    applyEmptyDijkstra(provider);

    assertEquals(
        BASE_STAKE + BALANCE + POOL_DEPOSIT,
        sigmaOf(provider.poolDistribution(RETIRE_EPOCH + 1).orElseThrow(), KEEPER),
        "Dijkstra EPOCH (POOLREAP before SNAP): the refund is in the mark");
  }

  /**
   * - A provider built before anything is armed pins NONE: it refuses a Dijkstra block (rather than
   * folding it with Conway's order) and the refused apply leaves its state untouched.
   */
  @Test
  @DisplayName("built unarmed, the provider refuses a Dijkstra block and keeps its state")
  void unarmedConstructionRefusesDijkstra() {
    LedgerAccountingProvider provider = providerAtSeedEpoch();
    LeiosPrototype.arm(LeiosPrototype.W42);
    var before = provider.state();

    assertThrows(IllegalStateException.class, () -> applyEmptyDijkstra(provider));

    assertEquals(before, provider.state());
    assertTrue(provider.poolDistribution(RETIRE_EPOCH + 1).isEmpty());
  }

  private static void applyEmptyDijkstra(LedgerAccountingProvider provider) {
    provider.apply(dijkstraBlock(RETIRE_EPOCH, List.of()), List.of(), List.of());
  }

  // ---- txIx across the closure and the block (vi) ----

  /** A Conway body spending {@code spend} that registers {@code stake} (reg_cert, tag 7). */
  private static byte[] registeringBody(byte[] spendTx, long fee, long out, int stake) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spendTx)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(baseAddress(0x96))
        .writeUInt(out)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, stake))
        .writeUInt(0)
        .toByteArray();
  }

  /**
   * + The closure's first transaction and the block's first both register at certificate index 0 of
   * the same slot. The block's transaction index continues after the closure's, so the two
   * registration pointers differ; a restart at 0 made them one pointer, and the later registration
   * displaced the earlier from the pointer map.
   */
  @Test
  @DisplayName("txIx continues across the closure and the block: two registrations, two pointers")
  void transactionIndexContinuesAfterTheClosure() throws ReflectiveOperationException {
    LeiosPrototype.arm(LeiosPrototype.W42);
    LedgerAccountingProvider provider = providerAtSeedEpoch();
    byte[] closureBody = registeringBody(FUNDING_TX, FEE, BASE_STAKE - FEE, 0x41);
    byte[] blockBody =
        registeringBody(Blake2b.hash256(closureBody), FEE, BASE_STAKE - 2 * FEE, 0x42);

    provider.apply(
        dijkstraBlock(
            SEED_EPOCH,
            List.of(
                new LedgerAccountingProvider.BodyTransaction(
                    blockBody, true, LedgerStateEventProjection.BodyFormat.CONWAY))),
        List.of(),
        List.of(
            new LedgerAccountingProvider.BodyTransaction(
                closureBody, true, LedgerStateEventProjection.BodyFormat.CONWAY)));

    java.lang.reflect.Field field = LedgerAccountingProvider.class.getDeclaredField("ledger");
    field.setAccessible(true);
    LedgerState ledger = (LedgerState) field.get(provider);
    assertEquals(
        2,
        ledger.snapshot().stakePointers().size(),
        "one pointer per registration: (slot, 0, 0) for the closure's, (slot, 1, 0) for the block's");
  }

  // ---- treasury (iv) and the per-credential sum (v) ----

  /** - Strict: a treasury an enacted withdrawal would drive below zero fails, not floors. */
  @Test
  @DisplayName("strict ledger: an enacted withdrawal beyond the treasury fails instead of flooring")
  void strictTreasuryFailsInsteadOfFlooring() {
    Credential account = Credential.keyHash(filled(28, 0x96));
    LedgerState strict = ledgerWithTreasury(10L, account);
    strict.setStrictTreasury(true);

    assertThrows(
        IllegalStateException.class, () -> strict.applyEnactedWithdrawals(Map.of(account, 20L)));

    LedgerState lenient = ledgerWithTreasury(10L, account);
    lenient.applyEnactedWithdrawals(Map.of(account, 20L));
    assertEquals(0L, lenient.pots().orElseThrow().treasury(), "the live node keeps its floor");
  }

  /** + Within the treasury both modes agree. */
  @Test
  @DisplayName("strict ledger: a withdrawal within the treasury is applied")
  void strictTreasuryAppliesAnAffordableWithdrawal() {
    Credential account = Credential.keyHash(filled(28, 0x96));
    LedgerState strict = ledgerWithTreasury(10L, account);
    strict.setStrictTreasury(true);

    strict.applyEnactedWithdrawals(Map.of(account, 4L));

    assertEquals(6L, strict.pots().orElseThrow().treasury());
    assertEquals(4L, strict.rewardBalanceOf(account));
  }

  /** - Two withdrawals to one credential whose sum wraps a long fail closed. */
  @Test
  @DisplayName("withdrawalsByCredential: an overflowing per-credential sum fails closed")
  void perCredentialSumDoesNotWrap() {
    com.zw3rk.bean.ledger.conway.Governance.GovAction.TreasuryWithdrawals w =
        new com.zw3rk.bean.ledger.conway.Governance.GovAction.TreasuryWithdrawals(
            List.of(DELEGATOR_ACCOUNT, DELEGATOR_ACCOUNT),
            List.of(Long.MAX_VALUE, 2L),
            java.math.BigInteger.ZERO,
            Optional.empty());
    LedgerAccountingGovernanceState.BoundaryPlan plan =
        new LedgerAccountingGovernanceState.BoundaryPlan(
            false, new byte[0], 1L, null, new java.util.LinkedHashSet<>(), List.of(w));

    assertThrows(ArithmeticException.class, plan::withdrawalsByCredential);
  }

  private static LedgerState ledgerWithTreasury(long treasury, Credential account) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    ledger.seedPots(new Pots(treasury, MAX_SUPPLY - treasury, 0L));
    ledger.seedRegisteredStake(List.of(account));
    ledger.beginBlock(new com.zw3rk.bean.ledger.conway.LedgerPoint(1L, bytes(32, 0x01)));
    return ledger;
  }

  private static LedgerAccountingProvider.ChainIdentity chain() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static LedgerAccountingProvider.Block dijkstraBlock(
      long epoch, List<LedgerAccountingProvider.BlockTransaction> transactions) {
    return new LedgerAccountingProvider.Block(
        chain(),
        0L,
        Optional.empty(),
        new LedgerAccountingProvider.Point(10_000L, bytes(32, 0x35)),
        epoch,
        12,
        0,
        bytes(28, 0x7A),
        transactions);
  }

  private static long sigmaOf(
      LedgerAccountingProvider.PoolDistributionView distribution, byte[] poolId) {
    return distribution.pools().stream()
        .filter(p -> Arrays.equals(p.poolId(), poolId))
        .mapToLong(LedgerAccountingProvider.PoolStakeView::stakeNumerator)
        .findFirst()
        .orElse(0L);
  }

  private static byte[] rewardAccount(int hashByte) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    Arrays.fill(account, 1, 29, (byte) hashByte);
    return account;
  }

  /**
   * A provider restored from a checkpoint of a fold at {@code SEED_EPOCH} where {@code RETIRING}
   * (reward account 0x96) retires at {@code RETIRE_EPOCH} and 0x96's {@code BASE_STAKE} delegates
   * to {@code KEEPER}.
   */
  private static LedgerAccountingProvider providerAtSeedEpoch() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    Credential delegator = Credential.keyHash(filled(28, 0x96));
    PoolParameters retiringParams =
        new PoolParameters(
            1_000L,
            340L,
            Ratio.of(1, 50),
            delegator,
            List.of(Credential.keyHash(filled(28, 0x77))));
    PoolParameters keeperParams =
        new PoolParameters(
            1_000L,
            340L,
            Ratio.of(1, 50),
            Credential.keyHash(filled(28, 0x95)),
            List.of(Credential.keyHash(filled(28, 0x77))));
    byte[] vrfRetiring = bytes(32, 0xDA);
    byte[] vrfKeeper = bytes(32, 0xDB);
    // The live registration set (pool id to VRF) must be seeded before the parameters: it gates
    // seedPoolParams and becomes the frozen pool set the mark's distribution filters by.
    ledger.seedPoolVrfKeys(Map.of(bytesHex(RETIRING), vrfRetiring, bytesHex(KEEPER), vrfKeeper));
    Map<String, PoolParameters> params =
        Map.of(bytesHex(RETIRING), retiringParams, bytesHex(KEEPER), keeperParams);
    ledger.seedPoolParams(params);
    ledger.seedCurrentPoolParams(params);
    ledger.seedPendingRetirements(Map.of(bytesHex(RETIRING), RETIRE_EPOCH));
    ledger.seedDelegations(Map.of(delegator, KEEPER));
    ledger.seedRegisteredStake(List.of(delegator));
    ledger.seedRewards(Map.of(delegator, BALANCE));
    // The delegator's stake is live UTxO (as in a followed chain), not rewards.
    byte[] fundingTx = FUNDING_TX;
    ledger.seedUtxo(new Transaction.Input(fundingTx, 0), baseAddress(0x96), BASE_STAKE);
    ledger.seedPoolDeposit(POOL_DEPOSIT);
    LedgerAccountingProvider.UtxoSeed liveFunding =
        new LedgerAccountingProvider.UtxoSeed(
            new LedgerDryRun.InputRef(fundingTx, 0),
            new LedgerTransactionProjection.Output(
                baseAddress(0x96), new LedgerTransactionProjection.Value(BASE_STAKE, List.of())));
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
        "CONWAY",
        new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8),
        LedgerStateCheckpointCodec.encode(ledger.snapshot()),
        bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(liveFunding),
        0L);
  }

  private static byte[] bootstrapProtocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 6) {
        writer.writeUInt(POOL_DEPOSIT);
      } else if (i == 9 || i == 10 || i == 11 || i == 30) {
        writer.writeTag(30).writeArrayHeader(2).writeUInt(i == 10 ? 3 : 0).writeUInt(1000);
      } else if (i == 12) {
        writer.writeArrayHeader(2).writeUInt(9).writeUInt(0);
      } else if (i == 15) {
        writer.writeMapHeader(0);
      } else if (i == 16) {
        writer.writeArrayHeader(2);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
        writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10);
      } else if (i == 17 || i == 18) {
        writer.writeArrayHeader(2).writeUInt(1).writeUInt(1);
      } else if (i == 22) {
        writer.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        writer.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          writer.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        writer.writeUInt(i);
      }
    }
    return writer.toByteArray();
  }

  /** A CIP-19 base address whose staking credential is {@code stakeByte}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) stakeByte);
    return address;
  }

  private static String bytesHex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static byte[] filled(int n, int b) {
    return bytes(n, b);
  }
}
