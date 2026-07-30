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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Constructor;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class LedgerAccountingProviderTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  @Test
  void checkpointIsDeterministicVersionedCopySafeAndIdentityBound() {
    LedgerAccountingProvider provider = provider();

    byte[] first = provider.checkpoint();
    byte[] second = provider.checkpoint();
    assertArrayEquals(first, second, "the same state has one deterministic checkpoint");

    first[0] ^= 0x7f;
    assertArrayEquals(second, provider.checkpoint(), "checkpoint access returns an owned copy");

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(identity(), provider.checkpoint());
    assertArrayEquals(provider.checkpoint(), restored.checkpoint(), "restore is byte-stable");

    byte[] truncated = Arrays.copyOf(second, second.length - 1);
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), truncated),
        "a truncated checkpoint must fail closed");

    byte[] corrupt = second.clone();
    corrupt[corrupt.length / 2] ^= 0x01;
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), corrupt),
        "the payload hash must reject corruption");

    byte[] trailing = Arrays.copyOf(second, second.length + 1);
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), trailing),
        "trailing data is not another checkpoint version");

    var wrong = new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x22));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingProvider.restore(wrong, second),
        "a checkpoint is bound to its exact chain identity");

    CborReader reader = new CborReader(MemorySegment.ofArray(second));
    assertEquals(4L, reader.readArrayHeader());
    String magic = reader.readTextString();
    long version = reader.readUInt();
    byte[] payload = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] hash = reader.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] unknownVersion =
        new CborWriter()
            .writeArrayHeader(4)
            .writeText(magic)
            .writeUInt(version + 1)
            .writeBytes(payload)
            .writeBytes(hash)
            .toByteArray();
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), unknownVersion),
        "an unknown checkpoint version must fail closed");
  }

  @Test
  void rollbackReplayAndCheckpointRestoreConverge() {
    LedgerAccountingProvider provider = provider();
    var firstPoint = new LedgerAccountingProvider.Point(1_000L, bytes(32, 0x31));
    var secondPoint = new LedgerAccountingProvider.Point(1_001L, bytes(32, 0x32));

    provider.apply(block(0L, firstPoint, 0x41));
    provider.apply(blockWithParent(1L, firstPoint, secondPoint, 42L, 0x42, List.of()));
    byte[] direct = provider.checkpoint();

    provider.rollbackTo(LedgerAccountingProvider.Frontier.at(firstPoint, 0L));
    provider.apply(blockWithParent(1L, firstPoint, secondPoint, 42L, 0x42, List.of()));
    assertArrayEquals(direct, provider.checkpoint(), "rollback then replay is byte-identical");

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(identity(), provider.checkpoint());
    assertArrayEquals(
        direct, restored.checkpoint(), "checkpoint restore preserves the replay frontier");
    assertEquals(secondPoint, restored.state().tip().orElseThrow());
    assertEquals(
        2L, restored.state().blocksThisEpoch().values().stream().mapToLong(Long::longValue).sum());
  }

  @Test
  void epochBoundaryRollbackRestoresTheWholeCheckpointAndReplaysByteIdentically() {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    LedgerAccountingProvider.Configuration configuration =
        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(7);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromGenesis(identity, configuration, inputs);
    LedgerAccountingProvider.Point parent = null;
    int[] preConwayMajors = {2, 3, 4, 5, 7};
    for (int index = 0; index < preConwayMajors.length; index++) {
      LedgerAccountingProvider.Point point =
          new LedgerAccountingProvider.Point(index + 1L, bytes(32, 0x70 + index));
      provider.apply(
          historicalBlock(
              identity,
              index,
              Optional.ofNullable(parent),
              point,
              index,
              preConwayMajors[index],
              List.of()));
      parent = point;
    }

    assertEquals(4L, provider.state().currentEpoch());
    byte[] beforeBoundary = provider.checkpoint();
    LedgerAccountingProvider.Frontier beforeBoundaryFrontier = provider.state().frontier();
    LedgerAccountingProvider.Point boundaryPoint =
        new LedgerAccountingProvider.Point(6L, bytes(32, 0x76));
    LedgerAccountingProvider.Block boundary =
        historicalBlock(identity, 5L, Optional.of(parent), boundaryPoint, 5L, 9, List.of());

    provider.apply(boundary);
    assertEquals(5L, provider.state().currentEpoch());
    byte[] afterBoundary = provider.checkpoint();

    provider.rollbackTo(beforeBoundaryFrontier);
    assertEquals(4L, provider.state().currentEpoch());
    assertArrayEquals(
        beforeBoundary,
        provider.checkpoint(),
        "rollback across the epoch boundary restores every checkpointed provider byte");

    provider.apply(boundary);
    assertArrayEquals(
        afterBoundary,
        provider.checkpoint(),
        "replaying the boundary after rollback reproduces the exact checkpoint bytes");
  }

  @Test
  void foldsARealTransactionCertificateFeeAndPoolStake() {
    LedgerAccountingProvider provider = provider();
    LedgerStateEventProjection.Credential staker = credential(0x71);
    LedgerAccountingProvider.Point firstPoint =
        new LedgerAccountingProvider.Point(1_000L, bytes(32, 0x31));

    provider.apply(
        block(
            0L,
            firstPoint,
            42L,
            0x41,
            List.of(stakeRegistrationDelegationTx(0x71, 0x7A, 9_000_000L, 170_000L))));

    LedgerAccountingProvider.AccountView account = provider.account(staker);
    assertTrue(account.registered(), "the real Conway register+delegate certificate is folded");
    assertEquals(
        9_000_000L, account.utxoStake(), "the real base-address output supplies live stake");
    assertEquals(170_000L, provider.state().pots().orElseThrow().fees(), "the tx fee is accrued");
    assertEquals(1L, provider.state().transactionsThisEpoch());

    LedgerAccountingProvider.ApplyResult boundary =
        provider.apply(
            blockWithParent(
                1L,
                firstPoint,
                new LedgerAccountingProvider.Point(2_000L, bytes(32, 0x32)),
                43L,
                0x42,
                List.of()));
    assertEquals(1L, boundary.boundaries().getFirst().completedEpoch().transactions());
    assertTrue(boundary.boundaries().getFirst().enactedActionIds().isEmpty());
    assertTrue(boundary.boundaries().getFirst().expiredActionIds().isEmpty());
    assertFalse(boundary.boundaries().getFirst().installed());
    LedgerAccountingProvider.PoolDistributionView next =
        provider.poolDistribution(44L).orElseThrow();
    assertEquals(9_000_000L, next.totalActiveStake());
    assertEquals(1, next.pools().size());
    assertArrayEquals(bytes(28, 0x7A), next.pools().getFirst().poolId());
    assertEquals(9_000_000L, next.pools().getFirst().stakeNumerator());
  }

  @Test
  void rotatesEpochAndAppliesARewardUpdate() {
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, 8),
            rewardLedgerCheckpoint(),
            bootstrapProtocol(),
            true,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(),
            0L);
    LedgerStateEventProjection.Credential poolRewardAccount = credential(0x72);

    LedgerAccountingProvider.ApplyResult result =
        provider.apply(
            block(
                0L,
                new LedgerAccountingProvider.Point(10_000L, bytes(32, 0x35)),
                43L,
                0x7A,
                List.of()));

    assertEquals(43L, result.state().currentEpoch());
    assertEquals(0L, result.state().pots().orElseThrow().fees(), "fees enter the reward pot");
    assertTrue(
        provider.account(poolRewardAccount).rewards() > 0,
        "the registered pool reward account receives the boundary's leader reward");
    assertEquals(4L, result.state().lifetimeBlocks().get(bytesHex(28, 0x7A)));
  }

  @Test
  void rejectsWrongChainEraOrderingDuplicatesAndRollbackOutsideTheWindow() {
    LedgerAccountingProvider provider = provider();
    LedgerAccountingProvider.Point p1 =
        new LedgerAccountingProvider.Point(30_000L, bytes(32, 0x61));
    LedgerAccountingProvider.Block first = block(0L, p1, 42L, 0x41, List.of());
    provider.apply(first);
    assertEquals(
        provider.state(), provider.apply(first).state(), "an exact redelivery is idempotent");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                block(
                    0L,
                    new LedgerAccountingProvider.Point(30_001L, bytes(32, 0x62)),
                    42L,
                    0x42,
                    List.of())),
        "the same block number with different data is not an exact redelivery");
    assertThrows(
        IllegalArgumentException.class,
        () -> provider.apply(block(0L, p1, 42L, 0x7F, List.of())),
        "even at the same point, changed block data is not an exact redelivery");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                new LedgerAccountingProvider.Block(
                    wrongIdentity(),
                    0L,
                    Optional.of(p1),
                    new LedgerAccountingProvider.Point(30_002L, bytes(32, 0x63)),
                    42L,
                    9,
                    0,
                    bytes(28, 0x43),
                    List.of())),
        "each block is chain-identity bound");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                new LedgerAccountingProvider.Block(
                    identity(),
                    0L,
                    Optional.of(p1),
                    new LedgerAccountingProvider.Point(30_002L, bytes(32, 0x63)),
                    42L,
                    8,
                    0,
                    bytes(28, 0x43),
                    List.of())),
        "a Conway provider does not silently move backwards to Babbage");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                blockWithParent(
                    1L,
                    p1,
                    new LedgerAccountingProvider.Point(29_999L, bytes(32, 0x64)),
                    42L,
                    0x44,
                    List.of())),
        "points must increase");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.rollbackTo(
                LedgerAccountingProvider.Frontier.at(
                    new LedgerAccountingProvider.Point(29_000L, bytes(32, 0x65)), 0L)),
        "a fabricated frontier at a retained block number fails closed");

    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                blockWithParent(
                    2L,
                    p1,
                    new LedgerAccountingProvider.Point(30_003L, bytes(32, 0x66)),
                    42L,
                    0x45,
                    List.of())),
        "a missing block is rejected instead of creating an inexact degraded continuation");
    assertTrue(
        Arrays.stream(LedgerAccountingProvider.StateView.class.getRecordComponents())
            .noneMatch(component -> component.getName().startsWith("degraded")),
        "fail-closed exact construction leaves no forgeable no-op state");
  }

  @Test
  void acceptsOnlyTheAuditedDroppedByronEbbGapAndContinuesFromItsTrueFrontier() {
    GenesisContext accepted = genesisContext();
    LedgerAccountingProvider.Point lastOfEpochZero =
        new LedgerAccountingProvider.Point(21_599L, bytes(32, 0x51));
    accepted
        .provider()
        .apply(
            historicalBlock(
                accepted.identity(), 0L, Optional.empty(), lastOfEpochZero, 0L, 0, List.of()));

    LedgerAccountingProvider.Point firstOfEpochOne =
        new LedgerAccountingProvider.Point(21_600L, bytes(32, 0x53));
    LedgerAccountingProvider.ApplyResult afterEbb =
        accepted
            .provider()
            .apply(
                historicalBlock(
                    accepted.identity(),
                    2L,
                    Optional.of(lastOfEpochZero),
                    firstOfEpochOne,
                    1L,
                    1,
                    List.of()));

    assertEquals(1L, afterEbb.state().currentEpoch());
    assertEquals(
        LedgerAccountingProvider.Frontier.at(firstOfEpochOne, 2L),
        afterEbb.state().frontier(),
        "the provider retains the incoming block's real annotated frontier");

    LedgerAccountingProvider.Point continuation =
        new LedgerAccountingProvider.Point(21_601L, bytes(32, 0x54));
    accepted
        .provider()
        .apply(
            historicalBlock(
                accepted.identity(),
                3L,
                Optional.of(firstOfEpochOne),
                continuation,
                1L,
                1,
                List.of()));
    assertEquals(
        LedgerAccountingProvider.Frontier.at(continuation, 3L),
        accepted.provider().state().frontier(),
        "ordinary +1 contiguity resumes after the skipped EBB");

    GenesisContext sameEpoch = genesisContext();
    LedgerAccountingProvider.Point sameEpochTip =
        new LedgerAccountingProvider.Point(10_000L, bytes(32, 0x61));
    sameEpoch
        .provider()
        .apply(
            historicalBlock(
                sameEpoch.identity(), 0L, Optional.empty(), sameEpochTip, 0L, 0, List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            sameEpoch
                .provider()
                .apply(
                    historicalBlock(
                        sameEpoch.identity(),
                        2L,
                        Optional.of(new LedgerAccountingProvider.Point(10_001L, bytes(32, 0x62))),
                        new LedgerAccountingProvider.Point(10_002L, bytes(32, 0x63)),
                        0L,
                        1,
                        List.of())),
        "a same-epoch +2 gap is a dropped regular block, not an EBB");

    GenesisContext largerGap = genesisContext();
    LedgerAccountingProvider.Point largerGapTip =
        new LedgerAccountingProvider.Point(21_599L, bytes(32, 0x64));
    largerGap
        .provider()
        .apply(
            historicalBlock(
                largerGap.identity(), 0L, Optional.empty(), largerGapTip, 0L, 0, List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            largerGap
                .provider()
                .apply(
                    historicalBlock(
                        largerGap.identity(),
                        3L,
                        Optional.of(new LedgerAccountingProvider.Point(21_600L, bytes(32, 0x65))),
                        new LedgerAccountingProvider.Point(21_600L, bytes(32, 0x66)),
                        1L,
                        1,
                        List.of())),
        "a gap larger than the one omitted EBB remains rejected");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            largerGap
                .provider()
                .apply(
                    historicalBlock(
                        largerGap.identity(),
                        2L,
                        Optional.of(new LedgerAccountingProvider.Point(43_200L, bytes(32, 0x67))),
                        new LedgerAccountingProvider.Point(43_200L, bytes(32, 0x68)),
                        2L,
                        1,
                        List.of())),
        "a +2 gap crossing more than the immediately-next epoch remains rejected");

    GenesisContext nonByron = genesisContext();
    LedgerAccountingProvider.Point shelleyTip =
        new LedgerAccountingProvider.Point(1L, bytes(32, 0x71));
    nonByron
        .provider()
        .apply(
            historicalBlock(
                nonByron.identity(), 0L, Optional.empty(), shelleyTip, 0L, 2, List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            nonByron
                .provider()
                .apply(
                    historicalBlock(
                        nonByron.identity(),
                        2L,
                        Optional.of(new LedgerAccountingProvider.Point(2L, bytes(32, 0x72))),
                        new LedgerAccountingProvider.Point(2L, bytes(32, 0x73)),
                        1L,
                        2,
                        List.of())),
        "the EBB exception is Byron-only");
  }

  @Test
  void preConwayEraObservationIsAtomicAcrossFailuresAndRollbackReplay() {
    GenesisContext context = genesisContext();
    byte[] atOrigin = context.provider().checkpoint();

    LedgerAccountingProvider.Block malformed =
        historicalBlock(
            context.identity(),
            0L,
            Optional.empty(),
            new LedgerAccountingProvider.Point(1L, bytes(32, 0x41)),
            0L,
            5,
            List.of(
                new LedgerAccountingProvider.BodyTransaction(
                    new byte[] {(byte) 0xff},
                    true,
                    LedgerStateEventProjection.BodyFormat.PRE_CONWAY)));
    assertThrows(RuntimeException.class, () -> context.provider().apply(malformed));
    assertArrayEquals(
        atOrigin,
        context.provider().checkpoint(),
        "failed decoding cannot leak an observed protocol era");

    LedgerAccountingProvider.Block overflowAfterObservation =
        historicalBlock(
            context.identity(),
            0L,
            Optional.empty(),
            new LedgerAccountingProvider.Point(2L, bytes(32, 0x42)),
            0L,
            5,
            bodyTransactions(
                List.of(donationTx(Long.MAX_VALUE), donationTx(1L)),
                LedgerStateEventProjection.BodyFormat.PRE_CONWAY));
    assertThrows(
        ArithmeticException.class, () -> context.provider().apply(overflowAfterObservation));
    assertArrayEquals(
        atOrigin,
        context.provider().checkpoint(),
        "a failed apply after era observation restores the prior observation");

    LedgerAccountingProvider.Block alonzo =
        historicalBlock(
            context.identity(),
            0L,
            Optional.empty(),
            new LedgerAccountingProvider.Point(3L, bytes(32, 0x43)),
            0L,
            5,
            List.of());
    context.provider().apply(alonzo);
    byte[] direct = context.provider().checkpoint();
    context.provider().rollbackTo(LedgerAccountingProvider.Frontier.origin());
    assertArrayEquals(
        atOrigin,
        context.provider().checkpoint(),
        "rollback restores the pre-block observed protocol era");
    context.provider().apply(alonzo);
    assertArrayEquals(
        direct,
        context.provider().checkpoint(),
        "rollback replay after an era observation is byte-deterministic");
  }

  @Test
  void malformedLaterTransactionIsAtomicAndBodyCborIsExact() {
    LedgerAccountingProvider provider = provider();
    byte[] before = provider.checkpoint();
    byte[] trailingBody = new CborWriter().writeMapHeader(0).writeUInt(1).toByteArray();

    assertThrows(
        RuntimeException.class,
        () ->
            provider.apply(
                block(
                    0L,
                    new LedgerAccountingProvider.Point(40_000L, bytes(32, 0x71)),
                    42L,
                    0x41,
                    List.of(
                        stakeRegistrationDelegationTx(0x71, 0x7A, 9_000_000L, 170_000L),
                        new byte[] {(byte) 0x84, (byte) 0xA0}))));
    assertArrayEquals(before, provider.checkpoint(), "earlier tx mutations cannot leak on failure");
    assertFalse(provider.account(credential(0x71)).registered());
    assertEquals(0L, provider.state().pots().orElseThrow().fees());

    assertThrows(
        RuntimeException.class,
        () ->
            provider.apply(
                new LedgerAccountingProvider.Block(
                    identity(),
                    0L,
                    Optional.empty(),
                    new LedgerAccountingProvider.Point(40_001L, bytes(32, 0x72)),
                    42L,
                    9,
                    0,
                    bytes(28, 0x41),
                    List.of(
                        new LedgerAccountingProvider.BodyTransaction(
                            trailingBody, true, LedgerStateEventProjection.BodyFormat.CONWAY)))),
        "transaction body CBOR must be exactly one complete item");
    assertArrayEquals(before, provider.checkpoint());
  }

  @Test
  void snapshotFactoryMatchesTheEquivalentLedgerCheckpoint() {
    byte[] snapshot = minimalSnapshotState();
    LedgerAccountingProvider.Point point =
        new LedgerAccountingProvider.Point(50_000L, bytes(32, 0x73));
    LedgerAccountingProvider fromSnapshot =
        LedgerAccountingProvider.fromSnapshotState(
            identity(),
            "CONWAY",
            configuration(),
            snapshot,
            LedgerAccountingProvider.Frontier.at(point, 0L),
            List.of(utxoSeed(bytes(32, 0x19), 0L, baseAddress(0x71), 9_000_000L)));
    LedgerAccountingProvider fromLedger =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            configuration(),
            snapshotEquivalentCheckpoint(),
            bootstrapProtocol(),
            true,
            LedgerAccountingProvider.Frontier.at(point, 0L),
            List.of(utxoSeed(bytes(32, 0x19), 0L, baseAddress(0x71), 9_000_000L)),
            0L);

    assertEquals(point, fromSnapshot.state().tip().orElseThrow());
    assertEquals(fromLedger.state().currentEpoch(), fromSnapshot.state().currentEpoch());
    assertEquals(fromLedger.state().pots(), fromSnapshot.state().pots());
    assertEquals(fromLedger.state().blocksThisEpoch(), fromSnapshot.state().blocksThisEpoch());
    assertEquals(fromLedger.account(credential(0x71)), fromSnapshot.account(credential(0x71)));
    assertEquals(
        fromLedger.poolDistribution(42L).orElseThrow(),
        fromSnapshot.poolDistribution(42L).orElseThrow());
    assertEquals(fromLedger.protocol().orElseThrow(), fromSnapshot.protocol().orElseThrow());
  }

  @Test
  void legacyConversionRetainsExactSupplementalPendingTreasuryDonation() {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L);
    LedgerAccountingProvider.GenesisInputs genesis =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    LedgerAccountingProvider.Configuration configuration =
        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, genesis);
    long tipSlot = 42L * 86_400L;
    LedgerAccountingProvider.Point point =
        new LedgerAccountingProvider.Point(tipSlot, bytes(32, 0x73));
    byte[] supplementalSnapshot = minimalSnapshotState(13L, 42L, tipSlot);
    List<LedgerAccountingProvider.UtxoSeed> liveUtxo =
        List.of(utxoSeed(bytes(32, 0x19), 0L, baseAddress(0x71), 9_000_000L));
    LedgerAccountingProvider supplemental =
        LedgerAccountingProvider.fromSnapshotState(
            identity,
            configuration,
            genesis,
            supplementalSnapshot,
            LedgerAccountingProvider.Frontier.at(point, 0L),
            liveUtxo);
    LedgerAccountingProvider converted =
        LedgerAccountingProvider.fromLegacyLedgerCheckpoint(
            identity,
            configuration,
            genesis,
            ledgerCheckpointOf(supplemental),
            supplementalSnapshot,
            LedgerAccountingProvider.Frontier.at(point, 0L),
            liveUtxo,
            new LedgerAccountingProvider.LegacyAccumulators(
                5L, Map.of("pool-a", 3L), Map.of("pool-a", 4L)));

    assertEquals(Optional.of(13L), converted.state().pendingTreasuryDonation());
    assertEquals(5L, converted.state().transactionsThisEpoch());
    assertEquals(Map.of("pool-a", 3L), converted.state().lifetimeBlocks());
    assertEquals(Map.of("pool-a", 4L), converted.state().lifetimePoolRewards());
  }

  @Test
  void malformedInnerCheckpointAndRestoredRollbackFloorFailClosed() {
    LedgerAccountingProvider provider = provider();
    provider.apply(
        block(
            0L,
            new LedgerAccountingProvider.Point(60_000L, bytes(32, 0x74)),
            42L,
            0x41,
            List.of()));
    byte[] checkpoint = provider.checkpoint();
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restore(identity(), corruptInnerLedger(checkpoint)));

    LedgerAccountingProvider restored = LedgerAccountingProvider.restore(identity(), checkpoint);
    restored.rollbackTo(restored.state().frontier());
    assertThrows(
        RuntimeException.class,
        () ->
            restored.rollbackTo(
                LedgerAccountingProvider.Frontier.at(
                    new LedgerAccountingProvider.Point(59_999L, bytes(32, 0x75)), 0L)),
        "a restored checkpoint's tip is its explicit rollback floor");
  }

  @Test
  void exactFrontierBindsTheFirstSuccessorAndOriginIsRollbackReachable() {
    LedgerAccountingProvider provider = provider();
    byte[] atOrigin = provider.checkpoint();
    assertEquals(LedgerAccountingProvider.Frontier.origin(), provider.state().frontier());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                block(
                    1L,
                    new LedgerAccountingProvider.Point(69_999L, bytes(32, 0x1F)),
                    42L,
                    0x40,
                    List.of())),
        "the first block after origin must be canonical block zero");

    LedgerAccountingProvider.Point first =
        new LedgerAccountingProvider.Point(70_000L, bytes(32, 0x20));
    LedgerAccountingProvider.Block canonical = block(0L, first, 42L, 0x41, List.of());
    provider.apply(canonical);
    assertEquals(provider.state(), provider.apply(canonical).state());
    assertEquals(LedgerAccountingProvider.Frontier.at(first, 0L), provider.state().frontier());
    provider.rollbackTo(LedgerAccountingProvider.Frontier.origin());
    assertEquals(LedgerAccountingProvider.Frontier.origin(), provider.state().frontier());
    assertArrayEquals(atOrigin, provider.checkpoint());
  }

  @Test
  void requiresExactParentStrictlyLaterSlotAndAnActualRollbackPoint() {
    LedgerAccountingProvider.Point floor =
        new LedgerAccountingProvider.Point(70_000L, bytes(32, 0x20));
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            configuration(),
            seededLedgerCheckpoint(),
            null,
            false,
            LedgerAccountingProvider.Frontier.at(floor, 9L),
            List.of(),
            0L);
    byte[] atFloor = provider.checkpoint();
    LedgerAccountingProvider.Point first =
        new LedgerAccountingProvider.Point(70_001L, bytes(32, 0x21));
    assertThrows(
        IllegalArgumentException.class,
        () -> provider.apply(blockWithParent(11L, floor, first, 42L, 0x41, List.of())),
        "a settled block-nine frontier requires block ten as its first successor");
    provider.apply(blockWithParent(10L, floor, first, 42L, 0x41, List.of()));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                blockWithParent(
                    11L,
                    floor,
                    new LedgerAccountingProvider.Point(70_002L, bytes(32, 0x22)),
                    42L,
                    0x42,
                    List.of())),
        "a numerically contiguous block must still name the exact current parent");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                blockWithParent(
                    11L,
                    first,
                    new LedgerAccountingProvider.Point(70_001L, bytes(32, 0x7F)),
                    42L,
                    0x42,
                    List.of())),
        "a sibling hash at the same slot is not later in chain order");

    LedgerAccountingProvider.Point second =
        new LedgerAccountingProvider.Point(70_003L, bytes(32, 0x23));
    provider.apply(blockWithParent(11L, first, second, 42L, 0x42, List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.rollbackTo(
                LedgerAccountingProvider.Frontier.at(
                    new LedgerAccountingProvider.Point(70_002L, bytes(32, 0x24)), 10L)),
        "a fabricated point between two retained blocks cannot become the provider tip");

    provider.rollbackTo(LedgerAccountingProvider.Frontier.at(floor, 9L));
    assertArrayEquals(atFloor, provider.checkpoint(), "the exact seed floor is rollback-reachable");
  }

  @Test
  void snapshotSeedStreamsTheFullUtxoIndexAndContinuesAfterASpend() {
    LedgerAccountingProvider.Point floor =
        new LedgerAccountingProvider.Point(50_000L, bytes(32, 0x73));
    byte[] seededTxId = bytes(32, 0x19);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromSnapshotState(
            identity(),
            "CONWAY",
            configuration(),
            minimalSnapshotState(),
            LedgerAccountingProvider.Frontier.at(floor, 0L),
            List.of(utxoSeed(seededTxId, 0L, baseAddress(0x71), 9_000_000L)));

    assertThrows(
        IllegalArgumentException.class,
        () ->
            provider.apply(
                blockWithParent(
                    2L,
                    floor,
                    new LedgerAccountingProvider.Point(50_001L, bytes(32, 0x74)),
                    42L,
                    0x41,
                    List.of())),
        "the snapshot's annotated block zero requires block one as its successor");
    provider.apply(
        blockWithParent(
            1L,
            floor,
            new LedgerAccountingProvider.Point(50_001L, bytes(32, 0x74)),
            42L,
            0x41,
            List.of(spendTx(seededTxId, 0L, 0x72, 8_800_000L, 200_000L))));

    assertEquals(0L, provider.account(credential(0x71)).utxoStake());
    assertEquals(8_800_000L, provider.account(credential(0x72)).utxoStake());
    assertEquals(200_000L, provider.state().pots().orElseThrow().fees());
  }

  @Test
  void invalidTransactionAccruesExactCollateralFeeAndReturnStake() {
    LedgerAccountingProvider.Point floor =
        new LedgerAccountingProvider.Point(80_000L, bytes(32, 0x30));
    byte[] collateralTxId = bytes(32, 0x31);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            configuration(),
            seededLedgerCheckpoint(),
            null,
            false,
            LedgerAccountingProvider.Frontier.at(floor, 9L),
            List.of(utxoSeed(collateralTxId, 0L, baseAddress(0x71), 5_000_000L)),
            0L);

    provider.apply(
        blockWithParent(
            10L,
            floor,
            new LedgerAccountingProvider.Point(80_001L, bytes(32, 0x32)),
            42L,
            0x41,
            List.of(invalidCollateralTx(collateralTxId, 0L, 0x72, 3_000_000L, 2_000_000L))));

    assertEquals(0L, provider.account(credential(0x71)).utxoStake());
    assertEquals(3_000_000L, provider.account(credential(0x72)).utxoStake());
    assertEquals(2_000_000L, provider.state().pots().orElseThrow().fees());
  }

  @Test
  void supportsHistoricalConstructionAndRejectsMalformedBodyData() {
    LedgerAccountingProvider historical =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "BABBAGE",
            configuration(),
            seededLedgerCheckpoint(),
            null,
            false,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(),
            0L);
    assertEquals("BABBAGE", historical.state().era());

    byte[] fiveItems =
        new CborWriter()
            .writeArrayHeader(5)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeBool(true)
            .writeNull()
            .writeNull()
            .toByteArray();
    byte[] trailing =
        new CborWriter()
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeBool(true)
            .writeNull()
            .writeUInt(1)
            .toByteArray();
    LedgerAccountingProvider provider = provider();
    assertThrows(
        RuntimeException.class,
        () ->
            provider.apply(
                new LedgerAccountingProvider.Block(
                    identity(),
                    0L,
                    Optional.empty(),
                    new LedgerAccountingProvider.Point(90_000L, bytes(32, 0x40)),
                    42L,
                    9,
                    0,
                    bytes(28, 0x41),
                    List.of(
                        new LedgerAccountingProvider.BodyTransaction(
                            fiveItems, true, LedgerStateEventProjection.BodyFormat.CONWAY)))));
    assertThrows(
        RuntimeException.class,
        () ->
            provider.apply(
                new LedgerAccountingProvider.Block(
                    identity(),
                    0L,
                    Optional.empty(),
                    new LedgerAccountingProvider.Point(90_001L, bytes(32, 0x41)),
                    42L,
                    9,
                    0,
                    bytes(28, 0x41),
                    List.of(
                        new LedgerAccountingProvider.BodyTransaction(
                            trailing, true, LedgerStateEventProjection.BodyFormat.CONWAY)))));
  }

  @Test
  void validlyRehashedSemanticCheckpointTamperingFailsClosed() {
    LedgerAccountingProvider provider = provider();
    provider.apply(
        block(
            0L,
            new LedgerAccountingProvider.Point(100_000L, bytes(32, 0x50)),
            42L,
            0x41,
            List.of()));

    byte[] absentTip = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] inconsistentFrontier =
        replaceCheckpointPayloadField(provider.checkpoint(), 3, absentTip);
    assertThrows(
        IllegalStateException.class,
        () -> LedgerAccountingProvider.restore(identity(), inconsistentFrontier),
        "a rehashed payload cannot detach a known block number/fingerprint from its tip");

    LedgerAccountingProvider.Point floor =
        new LedgerAccountingProvider.Point(100_100L, bytes(32, 0x51));
    LedgerAccountingProvider withLiveIndex =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            configuration(),
            seededLedgerCheckpoint(),
            null,
            false,
            LedgerAccountingProvider.Frontier.at(floor, 9L),
            List.of(utxoSeed(bytes(32, 0x52), 0L, baseAddress(0x71), 5_000_000L)),
            0L);
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] inconsistentStake =
        replaceCheckpointPayloadField(withLiveIndex.checkpoint(), 11, emptyMap);
    assertThrows(
        IllegalStateException.class,
        () -> LedgerAccountingProvider.restore(identity(), inconsistentStake),
        "a validly rehashed aggregate/index mismatch must fail semantic validation");
  }

  @Test
  void collateralFeeDerivationTracksEveryOutputWithinBlocksAndAcrossRestore() {
    byte[] seedTxId = bytes(32, 0x31);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            configuration(),
            seededLedgerCheckpoint(),
            null,
            false,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(utxoSeed(seedTxId, 0L, baseAddress(0x71), 6_000_000L)),
            0L);
    byte[] enterpriseSpend =
        spendToAddressTx(seedTxId, 0L, enterpriseAddress(0x62), 5_000_000L, 1_000_000L);
    byte[] enterpriseTxId = ConwayTx.decodeTransaction(enterpriseSpend).body().txId();
    byte[] firstInvalid =
        invalidCollateralTx(enterpriseTxId, 0L, baseAddress(0x72), 3_000_000L, Optional.empty());
    byte[] firstInvalidId = ConwayTx.decodeTransaction(firstInvalid).body().txId();
    LedgerAccountingProvider.Point firstPoint =
        new LedgerAccountingProvider.Point(120_000L, bytes(32, 0x70));
    provider.apply(block(0L, firstPoint, 42L, 0x41, List.of(enterpriseSpend, firstInvalid)));
    assertEquals(3_000_000L, provider.account(credential(0x72)).utxoStake());
    assertEquals(3_000_000L, provider.state().pots().orElseThrow().fees());
    byte[] firstCheckpoint = provider.checkpoint();

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(identity(), firstCheckpoint);
    byte[] consumeReturn = invalidCollateralTx(firstInvalidId, 0L, null, 0L, Optional.empty());
    LedgerAccountingProvider.Block second =
        blockWithParent(
            1L,
            firstPoint,
            new LedgerAccountingProvider.Point(120_001L, bytes(32, 0x71)),
            42L,
            0x42,
            List.of(consumeReturn));
    restored.apply(second);
    assertEquals(6_000_000L, restored.state().pots().orElseThrow().fees());
    restored.rollbackTo(LedgerAccountingProvider.Frontier.at(firstPoint, 0L));
    assertArrayEquals(firstCheckpoint, restored.checkpoint());

    byte[] beforeMissing = restored.checkpoint();
    assertThrows(
        IllegalStateException.class,
        () ->
            restored.apply(
                blockWithParent(
                    1L,
                    firstPoint,
                    new LedgerAccountingProvider.Point(120_002L, bytes(32, 0x72)),
                    42L,
                    0x42,
                    List.of(
                        invalidCollateralTx(bytes(32, 0x7F), 0L, null, 0L, Optional.empty())))));
    assertArrayEquals(beforeMissing, restored.checkpoint());
    assertThrows(
        IllegalStateException.class,
        () ->
            restored.apply(
                blockWithParent(
                    1L,
                    firstPoint,
                    new LedgerAccountingProvider.Point(120_003L, bytes(32, 0x73)),
                    42L,
                    0x42,
                    List.of(
                        invalidCollateralTx(
                            firstInvalidId, 0L, null, 0L, Optional.of(2_000_000L))))),
        "an explicit total collateral must equal inputs minus return");
  }

  @Test
  void treasuryDonationsAccumulateCheckpointTransferResetAndRollback() {
    LedgerAccountingProvider provider = provider();
    LedgerAccountingProvider.Point donationPoint =
        new LedgerAccountingProvider.Point(130_000L, bytes(32, 0x74));
    provider.apply(block(0L, donationPoint, 42L, 0x41, List.of(donationTx(7L))));
    assertEquals(Optional.of(7L), provider.state().pendingTreasuryDonation());
    byte[] pending = provider.checkpoint();
    assertEquals(
        Optional.of(7L),
        LedgerAccountingProvider.restore(identity(), pending).state().pendingTreasuryDonation());

    LedgerAccountingProvider.Block boundary =
        blockWithParent(
            1L,
            donationPoint,
            new LedgerAccountingProvider.Point(130_001L, bytes(32, 0x75)),
            43L,
            0x42,
            List.of());
    provider.apply(boundary);
    assertEquals(1_007L, provider.state().pots().orElseThrow().treasury());
    assertEquals(Optional.of(0L), provider.state().pendingTreasuryDonation());
    byte[] transferred = provider.checkpoint();
    provider.rollbackTo(LedgerAccountingProvider.Frontier.at(donationPoint, 0L));
    assertArrayEquals(pending, provider.checkpoint());
    provider.apply(boundary);
    assertArrayEquals(transferred, provider.checkpoint());

    LedgerAccountingProvider.Point snapshotPoint =
        new LedgerAccountingProvider.Point(50_000L, bytes(32, 0x73));
    LedgerAccountingProvider fromSnapshot =
        LedgerAccountingProvider.fromSnapshotState(
            identity(),
            "CONWAY",
            configuration(),
            minimalSnapshotState(13L),
            LedgerAccountingProvider.Frontier.at(snapshotPoint, 0L),
            List.of(utxoSeed(bytes(32, 0x19), 0L, baseAddress(0x71), 9_000_000L)));
    assertEquals(Optional.of(13L), fromSnapshot.state().pendingTreasuryDonation());

    LedgerAccountingProvider legacy =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            configuration(),
            seededLedgerCheckpoint(),
            bootstrapProtocol(),
            true,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(),
            5L);
    legacy.apply(
        block(
            0L,
            new LedgerAccountingProvider.Point(130_002L, bytes(32, 0x76)),
            43L,
            0x43,
            List.of()));
    assertEquals(1_005L, legacy.state().pots().orElseThrow().treasury());
    assertEquals(Optional.of(0L), legacy.state().pendingTreasuryDonation());
  }

  @Test
  void identityPointsAndCollectionsAreDefensivelyOwned() {
    byte[] genesis = bytes(32, 0x11);
    var identity = new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, genesis);
    genesis[0] = 0x7f;
    assertEquals(0x11, Byte.toUnsignedInt(identity.genesisHash()[0]));

    byte[] pointHash = bytes(32, 0x51);
    byte[] issuer = bytes(28, 0x61);
    var point = new LedgerAccountingProvider.Point(2_000L, pointHash);
    var block =
        new LedgerAccountingProvider.Block(
            identity(), 0L, Optional.empty(), point, 42L, 9, 0, issuer, List.of());
    pointHash[0] = 0;
    issuer[0] = 0;

    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity,
            "CONWAY",
            configuration(),
            seededLedgerCheckpoint(),
            null,
            false,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(),
            0L);
    provider.apply(block);
    var state = provider.state();
    assertEquals(0x51, Byte.toUnsignedInt(state.tip().orElseThrow().hash()[0]));
    assertEquals(0x61, Byte.toUnsignedInt(block.issuerPoolId()[0]));
    assertThrows(
        UnsupportedOperationException.class, () -> state.blocksThisEpoch().put("mutated", 1L));
  }

  @Test
  void publicContractDoesNotLeakMutableLedgerOrCallbackTypes() {
    List<String> forbidden =
        List.of(
            "com.zw3rk.bean.ledger.conway.LedgerState",
            "com.zw3rk.bean.ledger.conway.ProtocolParams",
            "com.zw3rk.bean.ledger.conway.Governance",
            "com.zw3rk.bean.ledger.conway.Ratify",
            "com.zw3rk.bean.ledger.conway.Enact",
            "java.util.function");

    for (Method method : LedgerAccountingProvider.class.getDeclaredMethods()) {
      if (!java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
        continue;
      }
      String signature = method.toGenericString();
      forbidden.forEach(
          name -> assertFalse(signature.contains(name), () -> "leaked from " + signature));
    }
    for (Class<?> nested : LedgerAccountingProvider.class.getDeclaredClasses()) {
      if (!java.lang.reflect.Modifier.isPublic(nested.getModifiers())) {
        continue;
      }
      for (Constructor<?> constructor : nested.getDeclaredConstructors()) {
        if (!java.lang.reflect.Modifier.isPublic(constructor.getModifiers())) {
          continue;
        }
        String signature = constructor.toGenericString();
        forbidden.forEach(
            name -> assertFalse(signature.contains(name), () -> "leaked from " + signature));
      }
      if (nested.isRecord()) {
        for (RecordComponent component : nested.getRecordComponents()) {
          String signature = component.getGenericType().getTypeName();
          forbidden.forEach(
              name -> assertFalse(signature.contains(name), () -> "leaked from " + signature));
        }
      }
    }
  }

  @Test
  void recursivelyAuditsEveryPublicSignatureAndValueObjectForOwnership() {
    Set<Type> visited = new HashSet<>();
    for (Method method : LedgerAccountingProvider.class.getMethods()) {
      assertSafeType(method.getGenericReturnType(), visited);
      for (Type parameter : method.getGenericParameterTypes()) {
        assertSafeType(parameter, visited);
      }
    }
    for (Class<?> nested : LedgerAccountingProvider.class.getDeclaredClasses()) {
      if (Modifier.isPublic(nested.getModifiers())) {
        assertSafeType(nested, visited);
      }
    }

    byte[] hash32 = bytes(32, 0x11);
    byte[] hash28 = bytes(28, 0x22);
    var chain = new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, hash32);
    var point = new LedgerAccountingProvider.Point(1L, hash32);
    var credential = new LedgerStateEventProjection.Credential(false, hash28);
    var action = new LedgerGovernanceProjection.ActionId(hash32, 0);
    var protocol = new LedgerAccountingProvider.ProtocolIdentity("CONWAY", hash32, true);
    var pool = new LedgerAccountingProvider.PoolStakeView(hash28, hash32, 1L, 2L, 3L);
    hash32[0] = 0;
    hash28[0] = 0;
    assertEquals(0x11, Byte.toUnsignedInt(chain.genesisHash()[0]));
    assertEquals(0x11, Byte.toUnsignedInt(point.hash()[0]));
    assertEquals(0x22, Byte.toUnsignedInt(credential.hash()[0]));
    assertEquals(0x11, Byte.toUnsignedInt(action.txId()[0]));
    assertEquals(0x11, Byte.toUnsignedInt(protocol.sha256()[0]));
    assertEquals(0x22, Byte.toUnsignedInt(pool.poolId()[0]));
    assertEquals(0x11, Byte.toUnsignedInt(pool.vrfKeyHash()[0]));

    var boundaryResult =
        new LedgerAccountingProvider.BoundaryResult(
            43L,
            protocol,
            List.of(action),
            List.of(),
            true,
            new LedgerAccountingProvider.EpochView(
                42L,
                new LedgerAccountingProvider.PotsView(1L, 2L, 3L),
                0L,
                0,
                0L,
                Map.of(),
                Map.of(),
                0L),
            List.of());
    var bodyTransaction =
        new LedgerAccountingProvider.BodyTransaction(
            emptyTxBody(), true, LedgerStateEventProjection.BodyFormat.CONWAY);
    var block =
        new LedgerAccountingProvider.Block(
            chain,
            1L,
            Optional.empty(),
            point,
            43L,
            9,
            0,
            bytes(28, 0x44),
            List.of(bodyTransaction));
    var poolDistribution =
        new LedgerAccountingProvider.PoolDistributionView(43L, 3L, List.of(pool));
    var state =
        new LedgerAccountingProvider.StateView(
            chain,
            "CONWAY",
            LedgerAccountingProvider.Frontier.at(point, 1L),
            43L,
            1L,
            Map.of("a", 1L),
            Map.of("a", 2L),
            Map.of("a", 3L),
            Optional.of(new LedgerAccountingProvider.PotsView(1L, 2L, 3L)),
            Optional.of(4L),
            Optional.of(protocol),
            Optional.of(0L));

    assertThrows(
        UnsupportedOperationException.class, () -> block.transactions().add(bodyTransaction));
    assertThrows(
        UnsupportedOperationException.class, () -> boundaryResult.enactedActionIds().add(action));
    assertThrows(UnsupportedOperationException.class, () -> poolDistribution.pools().add(pool));
    assertThrows(UnsupportedOperationException.class, () -> state.blocksThisEpoch().put("b", 2L));
    byte[] seedTxId = bytes(32, 0x66);
    var utxoSeed = utxoSeed(seedTxId, 0L, baseAddress(0x71), 1_000_000L);
    seedTxId[0] = 0;
    assertEquals(0x66, Byte.toUnsignedInt(utxoSeed.input().transactionId()[0]));
    byte[] tx =
        ((LedgerAccountingProvider.BodyTransaction) block.transactions().getFirst()).bodyCbor();
    tx[0] = 0;
    assertNotEquals(
        0,
        Byte.toUnsignedInt(
            ((LedgerAccountingProvider.BodyTransaction) block.transactions().getFirst())
                .bodyCbor()[0]));
  }

  @Test
  void chainIdentityDerivationIsDeterministicAndBindsEveryGenesisInput() {
    var schedule = new LedgerAccountingProvider.EpochSchedule(0L, 0L, 100L, 100L);
    var genesis =
        new LedgerAccountingProvider.GenesisInputs(
            "{\"protocolConsts\":{\"protocolMagic\":2}}",
            "{\"shelley\":2}",
            "{\"alonzo\":3}",
            "{\"conway\":4}",
            schedule);

    LedgerAccountingProvider.ChainIdentity first =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, genesis);
    LedgerAccountingProvider.ChainIdentity second =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, genesis);
    LedgerAccountingProvider.ChainIdentity changed =
        LedgerAccountingProvider.ChainIdentity.fromGenesis(
            "preview",
            0,
            2L,
            new LedgerAccountingProvider.GenesisInputs(
                genesis.byronJson(),
                genesis.shelleyJson(),
                genesis.alonzoJson(),
                "{\"conway\":5}",
                schedule));

    assertEquals(first, second);
    assertFalse(Arrays.equals(first.genesisHash(), changed.genesisHash()));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 3L, genesis));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingProvider.fromGenesis(identity(), configuration(), genesis));
  }

  @Test
  void firstNewEraBoundaryUsesTheBlockEraAndRollbackRestoresThePriorEra() {
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "BABBAGE",
            configuration(),
            seededLedgerCheckpoint(),
            bootstrapProtocol(),
            true,
            LedgerAccountingProvider.Frontier.origin(),
            List.of(),
            0L);

    LedgerAccountingProvider.ApplyResult applied =
        provider.apply(
            block(
                0L,
                new LedgerAccountingProvider.Point(140_000L, bytes(32, 0x77)),
                43L,
                0x41,
                List.of()));

    assertEquals("CONWAY", applied.boundaries().getFirst().candidateProtocol().era());
    provider.rollbackTo(LedgerAccountingProvider.Frontier.origin());
    assertEquals("BABBAGE", provider.state().era());
  }

  private static LedgerAccountingProvider provider() {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        "CONWAY",
        configuration(),
        seededLedgerCheckpoint(),
        bootstrapProtocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(),
        0L);
  }

  private static LedgerAccountingProvider.Configuration configuration() {
    return new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8);
  }

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static GenesisContext genesisContext() {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(208L, 4_492_800L, 21_600L, 86_400L);
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    LedgerAccountingProvider.Configuration configuration =
        LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    return new GenesisContext(
        identity, LedgerAccountingProvider.fromGenesis(identity, configuration, inputs));
  }

  private record GenesisContext(
      LedgerAccountingProvider.ChainIdentity identity, LedgerAccountingProvider provider) {}

  private static LedgerAccountingProvider.Block historicalBlock(
      LedgerAccountingProvider.ChainIdentity identity,
      long blockNo,
      Optional<LedgerAccountingProvider.Point> parent,
      LedgerAccountingProvider.Point point,
      long epoch,
      int protocolMajor,
      List<LedgerAccountingProvider.BlockTransaction> transactions) {
    return new LedgerAccountingProvider.Block(
        identity, blockNo, parent, point, epoch, protocolMajor, 0, null, transactions);
  }

  private static LedgerAccountingProvider.Block block(
      long blockNo, LedgerAccountingProvider.Point point, int issuerByte) {
    return block(blockNo, point, 42L, issuerByte, List.of());
  }

  private static LedgerAccountingProvider.Block block(
      long blockNo,
      LedgerAccountingProvider.Point point,
      long epoch,
      int issuerByte,
      List<byte[]> transactions) {
    return new LedgerAccountingProvider.Block(
        identity(),
        blockNo,
        Optional.empty(),
        point,
        epoch,
        9,
        0,
        bytes(28, issuerByte),
        bodyTransactions(transactions, LedgerStateEventProjection.BodyFormat.CONWAY));
  }

  private static LedgerAccountingProvider.Block blockWithParent(
      long blockNo,
      LedgerAccountingProvider.Point parent,
      LedgerAccountingProvider.Point point,
      long epoch,
      int issuerByte,
      List<byte[]> transactions) {
    return new LedgerAccountingProvider.Block(
        identity(),
        blockNo,
        Optional.of(parent),
        point,
        epoch,
        9,
        0,
        bytes(28, issuerByte),
        bodyTransactions(transactions, LedgerStateEventProjection.BodyFormat.CONWAY));
  }

  private static List<LedgerAccountingProvider.BlockTransaction> bodyTransactions(
      List<byte[]> standalone, LedgerStateEventProjection.BodyFormat format) {
    return standalone.stream()
        .map(
            bytes -> {
              ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(bytes);
              return (LedgerAccountingProvider.BlockTransaction)
                  new LedgerAccountingProvider.BodyTransaction(
                      decoded.rawBody(), decoded.valid(), format);
            })
        .toList();
  }

  private static byte[] spendTx(
      byte[] inputTxId, long inputIndex, int outputCredential, long outputCoin, long fee) {
    return spendToAddressTx(inputTxId, inputIndex, baseAddress(outputCredential), outputCoin, fee);
  }

  private static byte[] spendToAddressTx(
      byte[] inputTxId, long inputIndex, byte[] outputAddress, long outputCoin, long fee) {
    CborWriter body = new CborWriter().writeMapHeader(3);
    body.writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(inputIndex);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outputAddress)
        .writeUInt(1)
        .writeUInt(outputCoin);
    body.writeUInt(2).writeUInt(fee);
    return standalone(body.toByteArray(), true);
  }

  private static byte[] invalidCollateralTx(
      byte[] inputTxId,
      long inputIndex,
      int returnCredential,
      long returnCoin,
      long totalCollateral) {
    return invalidCollateralTx(
        inputTxId,
        inputIndex,
        baseAddress(returnCredential),
        returnCoin,
        Optional.of(totalCollateral));
  }

  private static byte[] invalidCollateralTx(
      byte[] inputTxId,
      long inputIndex,
      byte[] returnAddress,
      long returnCoin,
      Optional<Long> totalCollateral) {
    int fields = 4 + (returnAddress == null ? 0 : 1) + (totalCollateral.isPresent() ? 1 : 0);
    CborWriter body = new CborWriter().writeMapHeader(fields);
    body.writeUInt(0).writeTag(258).writeArrayHeader(0);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(inputIndex);
    if (returnAddress != null) {
      body.writeUInt(16)
          .writeMapHeader(2)
          .writeUInt(0)
          .writeBytes(returnAddress)
          .writeUInt(1)
          .writeUInt(returnCoin);
    }
    totalCollateral.ifPresent(value -> body.writeUInt(17).writeUInt(value));
    return standalone(body.toByteArray(), false);
  }

  private static byte[] donationTx(long donation) {
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeTag(258).writeArrayHeader(0);
    body.writeUInt(1).writeArrayHeader(0);
    body.writeUInt(2).writeUInt(0);
    body.writeUInt(22).writeUInt(donation);
    return standalone(body.toByteArray(), true);
  }

  private static byte[] standalone(byte[] body, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(valid)
        .writeNull()
        .toByteArray();
  }

  private static byte[] emptyTxBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] baseAddress(int stakingCredential) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) stakingCredential);
    return address;
  }

  private static byte[] enterpriseAddress(int paymentCredential) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, address.length, (byte) paymentCredential);
    return address;
  }

  private static byte[] rewardAddress(int stakingCredential) {
    byte[] address = new byte[29];
    address[0] = (byte) 0xE0;
    Arrays.fill(address, 1, address.length, (byte) stakingCredential);
    return address;
  }

  private static byte[] seededLedgerCheckpoint() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 42L);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(bytes(28, 0x7A), bytes(32, 0x7B), 0L, 1L, 0L)),
            0L));
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static byte[] rewardLedgerCheckpoint() {
    byte[] pool = bytes(28, 0x7A);
    Credential delegator = Credential.keyHash(bytes(28, 0x71));
    Credential rewardAccount = Credential.keyHash(bytes(28, 0x72));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, pool));
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(empty, empty, go, 42L);
    ledger.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    ledger.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(pool, bytes(32, 0x7B), 1L, 1L, 1L)), 1L));
    ledger.seedPoolParams(
        Map.of(
            bytesHex(28, 0x7A),
            new PoolParameters(0L, 340_000_000L, Ratio.ZERO, rewardAccount, List.of())));
    ledger.seedDelegations(Map.of(delegator, pool, rewardAccount, pool));
    ledger.seedRewards(Map.of(delegator, 0L, rewardAccount, 0L));
    ledger.seedBlocksPrevEpoch(Map.of(bytesHex(28, 0x7A), 10L));
    ledger.seedBlocksThisEpoch(Map.of(bytesHex(28, 0x7A), 4L));
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static byte[] stakeRegistrationDelegationTx(
      int credentialByte, int poolByte, long coin, long fee) {
    byte[] credential = bytes(28, credentialByte);
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) credentialByte);
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeTag(258).writeArrayHeader(0);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin);
    body.writeUInt(2).writeUInt(fee);
    body.writeUInt(4).writeArrayHeader(1).writeArrayHeader(4).writeUInt(11);
    writeCredential(body, credential);
    body.writeBytes(bytes(28, poolByte)).writeUInt(2_000_000L);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] bootstrapProtocol() {
    CborWriter writer = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 6) {
        writer.writeUInt(500_000_000L);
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

  private static byte[] minimalSnapshotState() {
    return minimalSnapshotState(0L);
  }

  private static byte[] minimalSnapshotState(long pendingTreasuryDonation) {
    return minimalSnapshotState(pendingTreasuryDonation, 42L, 50_000L);
  }

  private static byte[] minimalSnapshotState(
      long pendingTreasuryDonation, long currentEpoch, long tipSlot) {
    CborWriter gov = new CborWriter().writeArrayHeader(7);
    gov.writeArrayHeader(2).writeArrayHeader(4);
    for (int i = 0; i < 4; i++) {
      gov.writeArrayHeader(0);
    }
    gov.writeArrayHeader(0);
    gov.writeArrayHeader(0);
    gov.writeNull();
    gov.writeEncoded(bootstrapProtocol());
    gov.writeEncoded(bootstrapProtocol());
    gov.writeNull();
    gov.writeArrayHeader(2)
        .writeArrayHeader(4)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeNull();

    CborWriter snapshot = new CborWriter();
    writeSnapshot(snapshot);
    writeSnapshot(snapshot);
    writeSnapshot(snapshot);

    CborWriter state = new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(2);
    state
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(6)
        .writeUInt(currentEpoch)
        .writeMapHeader(1)
        .writeBytes(bytes(28, 0x7A))
        .writeUInt(3)
        .writeMapHeader(1)
        .writeBytes(bytes(28, 0x7A))
        .writeUInt(4)
        .writeArrayHeader(3)
        .writeArrayHeader(2)
        .writeUInt(1_000)
        .writeUInt(MAX_SUPPLY - 1_000)
        .writeArrayHeader(2)
        .writeArrayHeader(3)
        .writeArrayHeader(3)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeMapHeader(0)
        .writeMapHeader(1)
        .writeBytes(bytes(28, 0x7A))
        .writeArrayHeader(8)
        .writeBytes(bytes(32, 0x7B))
        .writeUInt(0)
        .writeUInt(0)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(bytes(28, 0x72))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .writeArrayHeader(1)
        .writeMapHeader(1);
    writeCredential(state, bytes(28, 0x71));
    state
        .writeArrayHeader(4)
        .writeUInt(7)
        .writeUInt(2_000_000)
        .writeBytes(bytes(28, 0x7A))
        .writeNull()
        .writeArrayHeader(6)
        .writeMapHeader(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeEncoded(gov.toByteArray())
        .writeMapHeader(1);
    writeCredential(state, bytes(28, 0x71));
    state.writeUInt(9_000_000L);
    state.writeUInt(pendingTreasuryDonation);
    state.writeArrayHeader(4).writeEncoded(snapshot.toByteArray()).writeUInt(0);
    state.writeArrayHeader(0);
    state
        .writeArrayHeader(2)
        .writeMapHeader(1)
        .writeBytes(bytes(28, 0x7A))
        .writeArrayHeader(3)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(9_000_007L)
        .writeUInt(9_000_007L)
        .writeUInt(9_000_007L)
        .writeBytes(bytes(32, 0x7B))
        .writeUInt(9_000_007L);
    state
        .writeArrayHeader(2)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(3)
        .writeUInt(tipSlot)
        .writeBytes(bytes(32, 0x73))
        .writeUInt(0)
        .writeUInt(0);
    return state.toByteArray();
  }

  private static void writeSnapshot(CborWriter writer) {
    writer.writeArrayHeader(2).writeMapHeader(1);
    writeCredential(writer, bytes(28, 0x71));
    writer.writeArrayHeader(2).writeUInt(9_000_007L).writeBytes(bytes(28, 0x7A));
    writer
        .writeMapHeader(1)
        .writeBytes(bytes(28, 0x7A))
        .writeArrayHeader(10)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(0)
        .writeBytes(bytes(32, 0x7B))
        .writeUInt(0)
        .writeUInt(0)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeUInt(0);
    writeCredential(writer, bytes(28, 0x72));
  }

  private static byte[] snapshotEquivalentCheckpoint() {
    byte[] pool = bytes(28, 0x7A);
    Credential staker = Credential.keyHash(bytes(28, 0x71));
    StakeSnapshot snapshot = new StakeSnapshot(Map.of(staker, 9_000_007L), Map.of(staker, pool));
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(snapshot, snapshot, snapshot, 42L);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(
                    pool, bytes(32, 0x7B), 9_000_007L, 9_000_007L, 9_000_007L)),
            9_000_007L));
    ledger.seedPoolVrfKeys(Map.of(bytesHex(28, 0x7A), bytes(32, 0x7B)));
    ledger.seedPoolParams(
        Map.of(
            bytesHex(28, 0x7A),
            new PoolParameters(
                0L, 0L, Ratio.ZERO, Credential.keyHash(bytes(28, 0x72)), List.of())));
    ledger.seedRewards(Map.of(staker, 7L));
    ledger.seedDelegations(Map.of(staker, pool));
    ledger.seedIncrementalStakeByCredential(Map.of(staker, 9_000_000L));
    ledger.seedBlocksPrevEpoch(Map.of(bytesHex(28, 0x7A), 3L));
    ledger.seedBlocksThisEpoch(Map.of(bytesHex(28, 0x7A), 4L));
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static byte[] corruptInnerLedger(byte[] checkpoint) {
    CborReader wrapper = new CborReader(MemorySegment.ofArray(checkpoint));
    wrapper.readArrayHeader();
    String magic = wrapper.readTextString();
    long version = wrapper.readUInt();
    byte[] payload = wrapper.readByteString().toArray(ValueLayout.JAVA_BYTE);
    CborReader payloadReader = new CborReader(MemorySegment.ofArray(payload));
    long fields = payloadReader.readArrayHeader();
    CborWriter changed = new CborWriter().writeArrayHeader(fields);
    for (int i = 0; i < fields; i++) {
      if (i == 10) {
        payloadReader.skipValue();
        changed.writeBytes(new byte[] {1, 2, 3});
      } else {
        changed.writeEncoded(payloadReader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    }
    byte[] changedPayload = changed.toByteArray();
    try {
      return new CborWriter()
          .writeArrayHeader(4)
          .writeText(magic)
          .writeUInt(version)
          .writeBytes(changedPayload)
          .writeBytes(MessageDigest.getInstance("SHA-256").digest(changedPayload))
          .toByteArray();
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static byte[] ledgerCheckpointOf(LedgerAccountingProvider provider) {
    LedgerAccountingCheckpointCodec.Decoded decoded =
        LedgerAccountingCheckpointCodec.unwrap(provider.checkpoint());
    CborReader payload = new CborReader(MemorySegment.ofArray(decoded.payload()));
    assertEquals(20L, payload.readArrayHeader());
    for (int index = 0; index < 10; index++) {
      payload.skipValue();
    }
    return payload.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static byte[] replaceCheckpointPayloadField(
      byte[] checkpoint, int replacementIndex, byte[] encodedReplacement) {
    CborReader wrapper = new CborReader(MemorySegment.ofArray(checkpoint));
    wrapper.readArrayHeader();
    String magic = wrapper.readTextString();
    long version = wrapper.readUInt();
    byte[] payload = wrapper.readByteString().toArray(ValueLayout.JAVA_BYTE);
    CborReader payloadReader = new CborReader(MemorySegment.ofArray(payload));
    long fields = payloadReader.readArrayHeader();
    CborWriter changed = new CborWriter().writeArrayHeader(fields);
    for (int i = 0; i < fields; i++) {
      if (i == replacementIndex) {
        payloadReader.skipValue();
        changed.writeEncoded(encodedReplacement);
      } else {
        changed.writeEncoded(payloadReader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    }
    byte[] changedPayload = changed.toByteArray();
    try {
      return new CborWriter()
          .writeArrayHeader(4)
          .writeText(magic)
          .writeUInt(version)
          .writeBytes(changedPayload)
          .writeBytes(MessageDigest.getInstance("SHA-256").digest(changedPayload))
          .toByteArray();
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static void assertSafeType(Type type, Set<Type> visited) {
    if (!visited.add(type)) {
      return;
    }
    String name = type.getTypeName();
    for (String forbidden :
        List.of(
            "com.zw3rk.bean.ledger.conway.LedgerState",
            "com.zw3rk.bean.ledger.conway.ProtocolParams",
            "com.zw3rk.bean.ledger.conway.Governance",
            "com.zw3rk.bean.ledger.conway.Ratify",
            "com.zw3rk.bean.ledger.conway.Enact",
            "java.util.function")) {
      assertFalse(name.contains(forbidden), () -> "leaked from " + name);
    }
    if (type instanceof ParameterizedType parameterized) {
      assertSafeType(parameterized.getRawType(), visited);
      for (Type argument : parameterized.getActualTypeArguments()) {
        assertSafeType(argument, visited);
      }
    } else if (type instanceof GenericArrayType array) {
      assertSafeType(array.getGenericComponentType(), visited);
    } else if (type instanceof Class<?> clazz) {
      if (clazz.isArray()) {
        assertSafeType(clazz.getComponentType(), visited);
      }
      if (clazz.getEnclosingClass() == LedgerAccountingProvider.class && clazz.isRecord()) {
        for (RecordComponent component : clazz.getRecordComponents()) {
          assertSafeType(component.getGenericType(), visited);
        }
        for (Constructor<?> constructor : clazz.getConstructors()) {
          for (Type parameter : constructor.getGenericParameterTypes()) {
            assertSafeType(parameter, visited);
          }
        }
      }
    }
  }

  private static LedgerAccountingProvider.ChainIdentity wrongIdentity() {
    return new LedgerAccountingProvider.ChainIdentity("preprod", 0, 1L, bytes(32, 0x12));
  }

  private static LedgerStateEventProjection.Credential credential(int value) {
    return new LedgerStateEventProjection.Credential(false, bytes(28, value));
  }

  private static LedgerAccountingProvider.UtxoSeed utxoSeed(
      byte[] transactionId, long index, byte[] address, long lovelace) {
    return new LedgerAccountingProvider.UtxoSeed(
        new LedgerDryRun.InputRef(transactionId, index),
        new LedgerTransactionProjection.Output(
            address, new LedgerTransactionProjection.Value(lovelace, List.of())));
  }

  private static void writeCredential(CborWriter writer, byte[] hash) {
    writer.writeArrayHeader(2).writeUInt(0).writeBytes(hash);
  }

  private static String bytesHex(int count, int value) {
    return java.util.HexFormat.of().formatHex(bytes(count, value));
  }

  private static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
