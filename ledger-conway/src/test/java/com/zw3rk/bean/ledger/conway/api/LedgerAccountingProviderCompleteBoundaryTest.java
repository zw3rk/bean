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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ActionTallyView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ApplyResult;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Block;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BlockTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.BodyTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ByronTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeMemberView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CurrentPoolView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.EpochView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RewardDelta;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.UtxoSeed;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.WithdrawalDelta;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.BodyFormat;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Asset;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Output;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection.Value;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Complete owner-neutral accounting-provider contract for the CUT-03K source boundary.
 *
 * <p>This suite deliberately tests only the zw3rk provider. Bean-index consumer migration and legacy
 * bean checkpoint conversion are separate commits.
 */
final class LedgerAccountingProviderCompleteBoundaryTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final String PROVIDER_V2_FIXTURE = "/ledger-accounting-provider/provider-v2.cbor";
  private static final String PROVIDER_V2_METADATA =
      "/ledger-accounting-provider/provider-v2.properties";

  @Test
  void publicBoundaryUsesTheExactCanonicalValueContract() throws Exception {
    assertTrue(BlockTransaction.class.isSealed());
    assertEquals(
        Set.of(BodyTransaction.class, ByronTransaction.class),
        Set.copyOf(Arrays.asList(BlockTransaction.class.getPermittedSubclasses())));
    assertRecord(
        BodyTransaction.class,
        component("bodyCbor", byte[].class),
        component("phase2Valid", boolean.class),
        component("bodyFormat", BodyFormat.class));
    assertRecord(
        ByronTransaction.class,
        component("transactionId", byte[].class),
        component("inputs", List.class),
        component("outputs", List.class));
    assertRecord(
        Block.class,
        component("chain", LedgerAccountingProvider.ChainIdentity.class),
        component("blockNo", long.class),
        component("parent", Optional.class),
        component("point", LedgerAccountingProvider.Point.class),
        component("epoch", long.class),
        component("protocolMajor", int.class),
        component("protocolMinor", int.class),
        component("issuerPoolId", byte[].class),
        component("transactions", List.class));
    assertRecord(
        UtxoSeed.class, component("input", InputRef.class), component("output", Output.class));
    assertRecord(
        LedgerAccountingProvider.LegacyAccumulators.class,
        component("txThisEpoch", long.class),
        component("lifetimeBlocks", Map.class),
        component("lifetimePoolRewards", Map.class));
    assertRecord(
        WithdrawalDelta.class,
        component("credential", Credential.class),
        component("amount", long.class));
    assertRecord(
        ApplyResult.class,
        component("state", LedgerAccountingProvider.StateView.class),
        component("boundaries", List.class),
        component("withdrawals", List.class),
        component("transactions", List.class));
    assertRecord(
        CurrentPoolView.class,
        component("poolId", byte[].class),
        component("delegatedStake", long.class),
        component("ownerDelegatedStake", long.class),
        component("setSnapshotStake", OptionalLong.class),
        component("optimalPoolCount", OptionalLong.class));
    assertRecord(
        EpochView.class,
        component("epoch", long.class),
        component("pots", LedgerAccountingProvider.PotsView.class),
        component("totalActiveStake", long.class),
        component("poolCount", int.class),
        component("rewardsPaid", long.class),
        component("activeStakePerPool", Map.class),
        component("blocksPerPool", Map.class),
        component("transactions", long.class));
    assertRecord(
        RewardDelta.class,
        component("credential", Credential.class),
        component("amount", long.class));
    assertRecord(
        CommitteeView.class,
        component("present", boolean.class),
        component("currentEpoch", OptionalLong.class),
        component("threshold", LedgerAccountingProvider.RationalView.class),
        component("members", List.class));
    assertRecord(
        CommitteeMemberView.class,
        component("cold", Credential.class),
        component("hot", Optional.class),
        component("termEpoch", long.class),
        component("resigned", boolean.class));
    assertRecord(
        ActionTallyView.class,
        component("actionId", ActionId.class),
        component("drep", LedgerAccountingProvider.RationalView.class),
        component("spo", LedgerAccountingProvider.RationalView.class),
        component("committee", Optional.class));

    assertComponents(
        LedgerAccountingProvider.BoundaryResult.class,
        "enteredEpoch",
        "candidateProtocol",
        "enactedActionIds",
        "expiredActionIds",
        "installed",
        "completedEpoch",
        "rewardDeltas");
    assertEquals(
        EpochView.class,
        recordComponent(LedgerAccountingProvider.BoundaryResult.class, "completedEpoch").getType());
    assertEquals(
        OptionalLong.class,
        recordComponent(LedgerAccountingProvider.ProtocolView.class, "optimalPoolCount").getType());

    Method currentPool = LedgerAccountingProvider.class.getMethod("currentPool", byte[].class);
    Method committee = LedgerAccountingProvider.class.getMethod("committee");
    Method actionTally = LedgerAccountingProvider.class.getMethod("actionTally", ActionId.class);
    Method drepVotingPower =
        LedgerAccountingProvider.class.getMethod("drepVotingPower", Credential.class);
    assertEquals(Optional.class, currentPool.getReturnType());
    assertEquals(Optional.class, committee.getReturnType());
    assertEquals(Optional.class, actionTally.getReturnType());
    assertEquals(OptionalLong.class, drepVotingPower.getReturnType());

    Set<String> nestedNames =
        Arrays.stream(LedgerAccountingProvider.class.getDeclaredClasses())
            .map(Class::getSimpleName)
            .collect(java.util.stream.Collectors.toUnmodifiableSet());
    assertFalse(nestedNames.contains("CredentialRef"), "use LedgerStateEventProjection.Credential");
    assertFalse(nestedNames.contains("ActionId"), "use LedgerGovernanceProjection.ActionId");
    assertFalse(
        Arrays.stream(LedgerAccountingProvider.StateView.class.getRecordComponents())
            .anyMatch(component -> component.getName().equals("withdrawals")),
        "withdrawal deltas are emitted per apply and never checkpoint/state");
  }

  @Test
  void sharedValueRejectsOnlyNegativeLovelaceAndKeepsSignedAssetQuantities() {
    Asset burn = new Asset(bytes(28, 0x51), new byte[] {0x01}, BigInteger.valueOf(-7));
    Value signedAssets = assertDoesNotThrow(() -> new Value(0L, List.of(burn)));
    assertEquals(BigInteger.valueOf(-7), signedAssets.assets().getFirst().quantity());
    assertThrows(IllegalArgumentException.class, () -> new Value(-1L, List.of()));
  }

  @Test
  void externalSeedAndByronInputsValidateAndOwnTheirValues() {
    byte[] transactionId = bytes(32, 0x21);
    byte[] address = enterpriseAddress(0x31);
    Output output = new Output(address, new Value(10L, List.of()));
    InputRef input = new InputRef(transactionId, 0L);
    UtxoSeed seed = new UtxoSeed(input, output);
    ByronTransaction byron = new ByronTransaction(transactionId, List.of(input), List.of(output));

    transactionId[0] = 0;
    address[0] = 0;
    assertEquals(0x21, Byte.toUnsignedInt(byron.transactionId()[0]));
    assertEquals(0x31, Byte.toUnsignedInt(seed.output().address()[1]));
    assertThrows(UnsupportedOperationException.class, () -> byron.inputs().add(input));
    assertThrows(UnsupportedOperationException.class, () -> byron.outputs().add(output));

    assertThrows(
        IllegalArgumentException.class,
        () -> new ByronTransaction(bytes(31, 0x21), List.of(), List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ByronTransaction(
                bytes(32, 0x21),
                List.of(),
                List.of(new Output(new byte[0], new Value(1L, List.of())))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new UtxoSeed(input, new Output(new byte[0], new Value(1L, List.of()))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ByronTransaction(
                bytes(32, 0x21),
                List.of(),
                List.of(
                    new Output(
                        enterpriseAddress(0x31),
                        new Value(
                            1L,
                            List.of(new Asset(bytes(28, 0x51), new byte[0], BigInteger.ONE)))))));
  }

  @Test
  void protocolVersionAndTransactionArmMustAgreeBeforeAnyFold() {
    BodyTransaction historical = new BodyTransaction(emptyBody(), true, BodyFormat.PRE_CONWAY);
    BodyTransaction conway = new BodyTransaction(emptyBody(), true, BodyFormat.CONWAY);
    ByronTransaction byron = new ByronTransaction(bytes(32, 0x22), List.of(), List.of());

    assertDoesNotThrow(() -> block(0L, 0, 0, List.of(byron)));
    assertDoesNotThrow(() -> block(0L, 1, 0, List.of(byron)));
    assertDoesNotThrow(() -> block(0L, 2, 0, List.of(historical)));
    assertDoesNotThrow(() -> block(0L, 8, 0, List.of(historical)));
    assertDoesNotThrow(() -> block(0L, 9, 0, List.of(conway)));
    assertDoesNotThrow(() -> block(0L, 10, 0, List.of(conway)));
    assertDoesNotThrow(() -> block(0L, -1, -1, List.of(historical)));
    assertDoesNotThrow(() -> block(0L, -1, -1, List.of(conway)));

    assertThrows(IllegalArgumentException.class, () -> block(0L, -1, 0, List.of(conway)));
    assertThrows(IllegalArgumentException.class, () -> block(0L, 9, -1, List.of(conway)));
    assertThrows(IllegalArgumentException.class, () -> block(0L, 0, 0, List.of(conway)));
    assertThrows(IllegalArgumentException.class, () -> block(0L, 2, 0, List.of(conway)));
    assertThrows(IllegalArgumentException.class, () -> block(0L, 9, 0, List.of(historical)));
    assertThrows(IllegalArgumentException.class, () -> block(0L, 9, 0, List.of(byron)));
    assertThrows(IllegalArgumentException.class, () -> block(0L, -1, -1, List.of(byron)));
    assertThrows(IllegalArgumentException.class, () -> block(0L, 9, 0, List.of(conway, byron)));
  }

  @Test
  void unknownProtocolAcceptsExplicitBodyFormatWithoutAdvancingEra() {
    LedgerAccountingProvider historical = provider("BABBAGE", ledgerWithRewards(false), List.of());
    ApplyResult historicalResult =
        historical.apply(block(0L, -1, -1, List.of(body(emptyBody(), BodyFormat.PRE_CONWAY))));
    assertEquals("BABBAGE", historicalResult.state().era());
    assertEquals(1, historicalResult.transactions().size());

    LedgerAccountingProvider conway = provider("CONWAY", ledgerWithRewards(false), List.of());
    ApplyResult conwayResult =
        conway.apply(block(0L, -1, -1, List.of(body(emptyBody(), BodyFormat.CONWAY))));
    assertEquals("CONWAY", conwayResult.state().era());
    assertEquals(1, conwayResult.transactions().size());
  }

  @Test
  void bodyTransactionViewsPreserveBlockOrder() {
    LedgerAccountingProvider provider = provider("CONWAY", ledgerWithRewards(false), List.of());
    ApplyResult result =
        provider.apply(
            block(
                0L,
                9,
                0,
                List.of(
                    body(emptyBody(1L), BodyFormat.CONWAY),
                    body(emptyBody(2L), BodyFormat.CONWAY))));

    assertEquals(
        List.of(1L, 2L),
        result.transactions().stream()
            .map(LedgerTransactionProjection.TransactionView::fee)
            .toList());
  }

  @Test
  void withdrawalsAreOrderedEphemeralAtomicAndEmptyOnExactRedelivery() {
    LedgerAccountingProvider provider = provider("CONWAY", ledgerWithRewards(true), List.of());
    Block first =
        block(
            0L,
            9,
            0,
            List.of(body(withdrawalBody(0x72, 22L, true, 0x71, 11L, false), BodyFormat.CONWAY)));

    ApplyResult applied = provider.apply(first);
    assertEquals(
        List.of(
            new WithdrawalDelta(neutralCredential(true, 0x72), 22L),
            new WithdrawalDelta(neutralCredential(false, 0x71), 11L)),
        applied.withdrawals());
    assertEquals(1, applied.transactions().size());
    assertFalse(
        Arrays.stream(applied.state().getClass().getRecordComponents())
            .anyMatch(component -> component.getName().equals("withdrawals")));
    byte[] afterFirst = provider.checkpoint();

    ApplyResult redelivered = provider.apply(first);
    assertTrue(redelivered.withdrawals().isEmpty());
    assertTrue(redelivered.transactions().isEmpty());
    assertArrayEquals(afterFirst, provider.checkpoint());

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restore(identity(), provider.checkpoint());
    ApplyResult restoredRedelivery = restored.apply(first);
    assertTrue(restoredRedelivery.withdrawals().isEmpty());
    assertTrue(restoredRedelivery.transactions().isEmpty());

    LedgerAccountingProvider atomic = provider("CONWAY", ledgerWithRewards(true), List.of());
    byte[] before = atomic.checkpoint();
    Block malformedLater =
        block(
            0L,
            9,
            0,
            List.of(
                body(withdrawalBody(0x71, 11L, false), BodyFormat.CONWAY),
                body(new byte[] {(byte) 0xff}, BodyFormat.CONWAY)));
    assertThrows(RuntimeException.class, () -> atomic.apply(malformedLater));
    assertArrayEquals(before, atomic.checkpoint());
    assertEquals(11L, atomic.account(neutralCredential(false, 0x71)).rewards());
    assertTrue(atomic.state().frontier().atOrigin());
  }

  @Test
  void explicitByronTransactionsFoldUtxoWithoutCallingABodyDecoder() {
    InputRef seedInput = new InputRef(bytes(32, 0x30), 0L);
    UtxoSeed seed =
        new UtxoSeed(seedInput, new Output(baseAddress(0x71), new Value(10L, List.of())));
    LedgerAccountingProvider provider = provider("BYRON", ledgerWithRewards(false), List.of(seed));
    ByronTransaction transaction =
        new ByronTransaction(
            bytes(32, 0x31),
            List.of(seedInput),
            List.of(new Output(baseAddress(0x72), new Value(7L, List.of()))));

    ApplyResult result = provider.apply(block(0L, 0, 0, List.of(transaction)));

    assertEquals(0L, provider.account(neutralCredential(false, 0x71)).utxoStake());
    assertEquals(7L, provider.account(neutralCredential(false, 0x72)).utxoStake());
    assertEquals(3L, result.state().pots().orElseThrow().fees());
    assertTrue(
        result.transactions().isEmpty(),
        "Byron has no Shelley standalone envelope/components, so no TransactionView is"
            + " synthesized");
  }

  @Test
  void currentPoolDistinguishesMissingSnapshotFromPresentZeroAndExposesOnlyAccounting() {
    byte[] poolId = bytes(28, 0x7a);
    LedgerAccountingProvider absentSnapshot =
        provider("CONWAY", poolLedger(false), poolUtxoSeeds());
    LedgerAccountingProvider presentEmptySnapshot =
        provider("CONWAY", poolLedger(true), poolUtxoSeeds());

    CurrentPoolView absent = absentSnapshot.currentPool(poolId).orElseThrow();
    CurrentPoolView presentZero = presentEmptySnapshot.currentPool(poolId).orElseThrow();

    assertEquals(12L, absent.delegatedStake());
    assertEquals(5L, absent.ownerDelegatedStake());
    assertTrue(absent.setSnapshotStake().isEmpty());
    assertEquals(OptionalLong.of(0L), presentZero.setSnapshotStake());
    assertTrue(absent.optimalPoolCount().isEmpty());
    assertTrue(absentSnapshot.currentPool(bytes(28, 0x7b)).isEmpty());
    assertComponents(
        CurrentPoolView.class,
        "poolId",
        "delegatedStake",
        "ownerDelegatedStake",
        "setSnapshotStake",
        "optimalPoolCount");
  }

  @Test
  void epochCommitteeAndTallyQueriesAreCanonicalAndHonestWhenUnavailable() {
    LedgerAccountingProvider provider = provider("CONWAY", ledgerWithRewards(false), List.of());
    assertTrue(provider.committee().isEmpty());
    assertTrue(provider.actionTally(new ActionId(bytes(32, 0x41), 0)).isEmpty());
    assertThrows(
        IllegalArgumentException.class, () -> new RewardDelta(neutralCredential(false, 0x71), -1L));
    assertThrows(
        IllegalArgumentException.class,
        () -> new WithdrawalDelta(neutralCredential(false, 0x71), -1L));
  }

  @Test
  void drepVotingPowerDistinguishesUnavailableUnknownAndKnownZero() {
    Credential delegated = neutralCredential(false, 0x72);
    Credential knownZero = neutralCredential(false, 0x73);
    Credential unknown = neutralCredential(false, 0x74);

    LedgerAccountingProvider unavailable = provider("CONWAY", drepLedger(false), List.of());
    unavailable.apply(
        block(0L, 9, 0, List.of(body(drepRegistrationDelegationBody(), BodyFormat.CONWAY))));
    assertTrue(unavailable.drepVotingPower(delegated).isEmpty());

    LedgerAccountingProvider available = provider("CONWAY", drepLedger(true), List.of());
    available.apply(
        block(0L, 9, 0, List.of(body(drepRegistrationDelegationBody(), BodyFormat.CONWAY))));
    assertEquals(OptionalLong.of(9L), available.drepVotingPower(delegated));
    assertEquals(OptionalLong.of(0L), available.drepVotingPower(knownZero));
    assertTrue(available.drepVotingPower(unknown).isEmpty());
  }

  @Test
  void conversionCoreProofRejectsDifferentGovernanceAtTheSameLedgerTip() {
    LedgerAccountingProvider legacy = provider("CONWAY", ledgerWithRewards(false), List.of());
    LedgerAccountingProvider supplemental = provider("CONWAY", ledgerWithRewards(false), List.of());

    legacy.apply(
        block(0L, 9, 0, List.of(body(drepRegistrationDelegationBody(), BodyFormat.CONWAY))));
    supplemental.apply(block(0L, 9, 0, List.of(body(emptyBody(), BodyFormat.CONWAY))));

    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerAccountingProvider.requireSameCore(legacy, supplemental, "provider-v2"));
  }

  @Test
  void frozenProviderV2CheckpointRequiresExplicitCompleteConversion() throws Exception {
    byte[] checkpoint = resource(PROVIDER_V2_FIXTURE);
    Properties metadata = properties(PROVIDER_V2_METADATA);

    assertEquals("6391ed9eb3288f003e59f5a693731066f2ee6500", metadata.getProperty("sourceSha"));
    assertEquals(metadata.getProperty("sha256"), HexFormat.of().formatHex(sha256(checkpoint)));
    CborReader wrapper = new CborReader(MemorySegment.ofArray(checkpoint));
    assertEquals(4L, wrapper.readArrayHeader());
    assertEquals(metadata.getProperty("magic"), wrapper.readTextString());
    assertEquals(Long.parseLong(metadata.getProperty("version")), wrapper.readUInt());
    byte[] payload = wrapper.readByteString().toArray(ValueLayout.JAVA_BYTE);
    assertEquals(metadata.getProperty("payloadSha256"), HexFormat.of().formatHex(sha256(payload)));
    assertEquals(
        Long.parseLong(metadata.getProperty("payloadArity")),
        new CborReader(MemorySegment.ofArray(payload)).readArrayHeader());

    IllegalArgumentException conversionRequired =
        assertThrows(
            IllegalArgumentException.class,
            () -> LedgerAccountingProvider.restore(identity(), checkpoint));
    assertTrue(conversionRequired.getMessage().contains("convertProviderV2"));
  }

  @Test
  void newlyEmittedProviderCheckpointUsesVersionThree() {
    CborReader wrapper =
        new CborReader(
            MemorySegment.ofArray(
                provider("CONWAY", ledgerWithRewards(false), List.of()).checkpoint()));

    assertEquals(4L, wrapper.readArrayHeader());
    assertEquals("bean-ledger-accounting-provider", wrapper.readTextString());
    assertEquals(3L, wrapper.readUInt());
  }

  private static LedgerAccountingProvider provider(
      String era, LedgerState ledger, List<UtxoSeed> liveUtxo) {
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        era,
        configuration(),
        LedgerStateCheckpointCodec.encode(ledger.snapshot()),
        null,
        false,
        LedgerAccountingProvider.Frontier.origin(),
        liveUtxo,
        0L);
  }

  private static LedgerState ledgerWithRewards(boolean rewards) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 0L);
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    if (rewards) {
      ledger.seedRewards(
          Map.of(
              com.zw3rk.bean.ledger.conway.Credential.keyHash(bytes(28, 0x71)),
              11L,
              com.zw3rk.bean.ledger.conway.Credential.scriptHash(bytes(28, 0x72)),
              22L));
    }
    return ledger;
  }

  private static LedgerState poolLedger(boolean snapshotsPresent) {
    byte[] poolId = bytes(28, 0x7a);
    com.zw3rk.bean.ledger.conway.Credential owner =
        com.zw3rk.bean.ledger.conway.Credential.keyHash(bytes(28, 0x71));
    com.zw3rk.bean.ledger.conway.Credential delegator =
        com.zw3rk.bean.ledger.conway.Credential.keyHash(bytes(28, 0x72));
    LedgerState ledger = new LedgerState();
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    if (snapshotsPresent) {
      StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
      ledger.seedSnapshots(empty, empty, empty, 0L);
    }
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(poolId, bytes(32, 0x7b), 0L, 1L, 0L)), 0L));
    ledger.seedPoolParams(
        Map.of(
            HexFormat.of().formatHex(poolId),
            new PoolParameters(0L, 340L, Ratio.ZERO, owner, List.of(owner))));
    ledger.seedDelegations(Map.of(owner, poolId, delegator, poolId));
    ledger.seedRewards(Map.of(owner, 1L, delegator, 1L));
    return ledger;
  }

  private static LedgerState drepLedger(boolean snapshotsPresent) {
    LedgerState ledger = new LedgerState();
    ledger.seedPots(new Pots(1_000L, MAX_SUPPLY - 1_000L, 0L));
    if (snapshotsPresent) {
      Credential stake = neutralCredential(false, 0x71);
      StakeSnapshot mark = new StakeSnapshot(Map.of(), Map.of());
      StakeSnapshot set =
          new StakeSnapshot(
              Map.of(com.zw3rk.bean.ledger.conway.Credential.keyHash(stake.hash()), 9L),
              Map.of());
      ledger.seedSnapshots(mark, set, mark, 0L);
    }
    return ledger;
  }

  private static List<UtxoSeed> poolUtxoSeeds() {
    return List.of(
        new UtxoSeed(
            new InputRef(bytes(32, 0x51), 0L),
            new Output(baseAddress(0x71), new Value(4L, List.of()))),
        new UtxoSeed(
            new InputRef(bytes(32, 0x52), 0L),
            new Output(baseAddress(0x72), new Value(6L, List.of()))));
  }

  private static LedgerAccountingProvider.Configuration configuration() {
    return new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 0L, 0L, 8);
  }

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static BodyTransaction body(byte[] body, BodyFormat format) {
    return new BodyTransaction(body, true, format);
  }

  private static Block block(
      long blockNo, int protocolMajor, int protocolMinor, List<BlockTransaction> transactions) {
    return new Block(
        identity(),
        blockNo,
        Optional.empty(),
        new LedgerAccountingProvider.Point(1_000L + blockNo, bytes(32, 0x31 + (int) blockNo)),
        0L,
        protocolMajor,
        protocolMinor,
        null,
        transactions);
  }

  private static byte[] emptyBody() {
    return emptyBody(0L);
  }

  private static byte[] emptyBody(long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] withdrawalBody(int firstCredential, long firstAmount, boolean firstScript) {
    return withdrawalBody(firstCredential, firstAmount, firstScript, 0, 0L, false, false);
  }

  private static byte[] withdrawalBody(
      int firstCredential,
      long firstAmount,
      boolean firstScript,
      int secondCredential,
      long secondAmount,
      boolean secondScript) {
    return withdrawalBody(
        firstCredential,
        firstAmount,
        firstScript,
        secondCredential,
        secondAmount,
        secondScript,
        true);
  }

  private static byte[] withdrawalBody(
      int firstCredential,
      long firstAmount,
      boolean firstScript,
      int secondCredential,
      long secondAmount,
      boolean secondScript,
      boolean includeSecond) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(5)
            .writeMapHeader(includeSecond ? 2 : 1);
    body.writeBytes(rewardAccount(firstCredential, firstScript)).writeUInt(firstAmount);
    if (includeSecond) {
      body.writeBytes(rewardAccount(secondCredential, secondScript)).writeUInt(secondAmount);
    }
    return body.toByteArray();
  }

  private static byte[] drepRegistrationDelegationBody() {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(3);
    writeDrepRegistration(body, 0x72);
    writeDrepRegistration(body, 0x73);
    body.writeArrayHeader(3).writeUInt(9);
    writeCredential(body, false, 0x71);
    writeCredential(body, false, 0x72);
    return body.toByteArray();
  }

  private static void writeDrepRegistration(CborWriter body, int fill) {
    body.writeArrayHeader(4).writeUInt(16);
    writeCredential(body, false, fill);
    body.writeUInt(0).writeNull();
  }

  private static void writeCredential(CborWriter body, boolean script, int fill) {
    body.writeArrayHeader(2).writeUInt(script ? 1 : 0).writeBytes(bytes(28, fill));
  }

  private static Credential neutralCredential(boolean script, int fill) {
    return new Credential(script, bytes(28, fill));
  }

  private static byte[] rewardAccount(int fill, boolean script) {
    byte[] address = new byte[29];
    address[0] = (byte) (script ? 0xf0 : 0xe0);
    Arrays.fill(address, 1, address.length, (byte) fill);
    return address;
  }

  private static byte[] baseAddress(int stakeFill) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, address.length, (byte) stakeFill);
    return address;
  }

  private static byte[] enterpriseAddress(int paymentFill) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, address.length, (byte) paymentFill);
    return address;
  }

  private static void assertRecord(Class<?> type, Component... components) {
    assertTrue(type.isRecord(), () -> type.getName() + " must be a record");
    RecordComponent[] actual = type.getRecordComponents();
    assertEquals(components.length, actual.length, type.getName());
    for (int index = 0; index < components.length; index++) {
      assertEquals(components[index].name(), actual[index].getName(), type.getName());
      assertEquals(components[index].type(), actual[index].getType(), type.getName());
    }
  }

  private static void assertComponents(Class<?> type, String... names) {
    assertEquals(
        List.of(names),
        Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).toList(),
        type.getName());
  }

  private static RecordComponent recordComponent(Class<?> type, String name) {
    return Arrays.stream(type.getRecordComponents())
        .filter(component -> component.getName().equals(name))
        .findFirst()
        .orElseThrow();
  }

  private static Component component(String name, Class<?> type) {
    return new Component(name, type);
  }

  private record Component(String name, Class<?> type) {}

  private static byte[] resource(String name) throws IOException {
    try (InputStream input =
        LedgerAccountingProviderCompleteBoundaryTest.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IOException("missing test resource " + name);
      }
      return input.readAllBytes();
    }
  }

  private static Properties properties(String name) throws IOException {
    Properties properties = new Properties();
    try (InputStream input =
        LedgerAccountingProviderCompleteBoundaryTest.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IOException("missing test resource " + name);
      }
      properties.load(input);
    }
    return properties;
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private static byte[] bytes(int count, int fill) {
    byte[] value = new byte[count];
    Arrays.fill(value, (byte) fill);
    return value;
  }
}
