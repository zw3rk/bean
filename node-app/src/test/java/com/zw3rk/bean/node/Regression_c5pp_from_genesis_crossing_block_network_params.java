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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * C5-PP review B1 (Opus review of f11efccf3, reproduced by its probe C5ppProbe). On a from-genesis
 * boot (magic-164) the B5 block validator, which the multi-peer gate judges with (StorageStage
 * builds it, FollowStage hands {@code bootStorage.blockValidator()} to {@code
 * MultiPeerFollowBoot.configuredGate}), runs on the network's parameters (FromGenesisParamFollower,
 * B1's GenesisParamState). With {@code -Dcardano.bean.ratify.enact} on by default, f11efccf3 also
 * wired it to the RATIFY monitor's frozen pulser, so the FIRST block of every epoch was judged
 * under the monitor's own holder array: on a from-genesis boot that is the built-in mainnet Conway
 * baseline plus the conway-genesis keys (GovernanceBoot's from-genesis seed,
 * ConwayGenesis.conwayPParams), not the network's parameters — maxTxExUnits.mem 14M against the
 * network's 16.5M. A crossing block carrying a 15.25M-mem transaction was refused.
 *
 * <p>Fix: on a from-genesis boot the monitor keeps the major-only wiring, and the validator asks
 * the follower for an epoch ahead of the tip: the network's parameters with the boundary's decided
 * updates ({@link LedgerStage#followNetworkDecidedParameters}, {@link
 * FromGenesisParamFollower#decidedArrayFor}). Fixture: the live magic-164 genesis files (B4Rig),
 * the real {@link GovernanceBoot#buildRatifyMonitor} with no served state, the default flag.
 */
final class Regression_c5pp_from_genesis_crossing_block_network_params {

  private static final String PROPERTY = "cardano.bean.ratify.enact";
  private static final long BOOTSTRAP = 4;
  private static final long E = BOOTSTRAP + 1;
  private static final long STEPS = 1_000_000_000L;

  private String previous;

  @BeforeEach
  void theShippedDefault() {
    previous = System.getProperty(PROPERTY);
    System.clearProperty(PROPERTY);
  }

  @AfterEach
  void restore() {
    if (previous != null) {
      System.setProperty(PROPERTY, previous);
    } else {
      System.clearProperty(PROPERTY);
    }
  }

  /**
   * (−) The probe's case: nothing enacted at E + 1. The crossing block is judged under the
   * network's 16.5M, not the holder's 14M, by the gate's judge and by the check path; (+) above the
   * network's limit it is still refused.
   */
  @Test
  void theCrossingBlockIsJudgedUnderTheNetworksParametersNotTheHolders() throws Exception {
    Rig r = rig(GovState.EMPTY, true);
    long network = r.networkTxMem();
    long holder = SnapshotLoader.protocolParamsFromArray(r.holder()).maxTxExUnitsMem();
    assertTrue(holder < network, "fixture: holder " + holder + " below network " + network);
    long between = (holder + network) / 2;
    long crossing = r.epochs().firstSlotOf(E + 1);

    assertFalse(exUnitsRefused(r.validator(), crossing, between), "gate judge, crossing block");
    assertFalse(
        r.validator().divergences(crossing, body(between)).stream()
            .anyMatch(d -> d.contains("ExUnitsTooBigUTxO")),
        "check path, crossing block");
    assertTrue(
        exUnitsRefused(r.validator(), crossing, network + 1, network + " mem"),
        "above the network's limit it is refused, against that limit");
  }

  /**
   * (−/+) A ParameterChange the monitor decided for E + 1 is applied over the NETWORK's parameters
   * for the crossing block, before the tip enters E + 1 (upstream ticks across the boundary first).
   */
  @Test
  void aDecidedRaiseAppliesToTheCrossingBlockOverTheNetworksParameters() throws Exception {
    long network = rig(GovState.EMPTY, true).networkTxMem();
    long raised = network + 1_000_000L;
    Rig r = rig(GovState.seeded(Map.of(proposalId(), procedure(raise(raised))), Map.of()), true);
    long crossing = r.epochs().firstSlotOf(E + 1);

    assertFalse(
        exUnitsRefused(r.validator(), crossing, network + 500_000L),
        "under the decided raise to " + raised);
    assertTrue(
        exUnitsRefused(r.validator(), crossing, raised + 1, raised + " mem"),
        "above the decided raise it is refused, against it");
    assertTrue(
        exUnitsRefused(r.validator(), r.epochs().firstSlotOf(E) + 10, network + 500_000L),
        "the tip's own epoch keeps the network's limit");
  }

  /** (+) Without the follower's lookahead the major-only wiring judges at the network's floor. */
  @Test
  void withoutTheLookaheadTheFloorIsTheNetworksNotTheHolders() throws Exception {
    long network = rig(GovState.EMPTY, true).networkTxMem();
    long raised = network + 1_000_000L;
    Rig r = rig(GovState.seeded(Map.of(proposalId(), procedure(raise(raised))), Map.of()), false);
    long crossing = r.epochs().firstSlotOf(E + 1);
    assertTrue(
        exUnitsRefused(r.validator(), crossing, network + 500_000L, network + " mem"),
        "the decided raise is not seen without the lookahead (the follower applies it later)");
  }

  // ---- fixture -------------------------------------------------------------------------------

  private record Rig(
      BlockValidator validator,
      GenesisParamState state,
      byte[] holder,
      EpochSchedule epochs,
      RatifyMonitor monitor) {
    long networkTxMem() {
      return SnapshotLoader.protocolParamsFromArray(state.enactedArrayFor(0)).maxTxExUnitsMem();
    }
  }

  private static Rig rig(GovState gov, boolean lookahead) throws Exception {
    EpochSchedule epochs = EpochSchedule.fromGenesis(B4Rig.shelley().epochLength());
    GenesisParamState state = B4Rig.b1State();
    Mempool mempool = B4Rig.armed(new HashMap<>(), 1 << 20);
    BlockValidator validator =
        SnapshotBoot.buildFromGenesisValidator(baseView(), null, B4Rig.g(), 0, B4Rig.shelley());
    FromGenesisParamFollower follower = FromGenesisParamFollower.armForTesting(state, mempool);
    follower.attachBlockValidator(validator);
    // GovernanceBoot's from-genesis RATIFY seed: the built-in baseline plus the conway keys.
    // Voting thresholds zeroed (update keys 25, 26) so the fixture's proposal ratifies with no
    // stake; they decide ratification only. The execution-unit caps stay the holder's own.
    byte[] holder =
        com.zw3rk.bean.ledger.conway.Enact.applyParameterChange(
            ConwayGenesis.parse(B4Rig.text("conway-genesis.json"))
                .conwayPParams(B4Rig.shelley().protocolMajor(), B4Rig.shelley().protocolMinor()),
            zeroThresholds());
    // C5-PP N1: inputs the monitor can trust (tracked DRep activity, one staked SPO), so its
    // decision is not suspect and the crossing block is judged.
    GovernanceTracker governance =
        new GovernanceTracker(
            gov.withDRepActivity(com.zw3rk.bean.ledger.conway.DRepActivity.EMPTY),
            VoteDelegationState.EMPTY);
    GovernanceBoot.RatifySeed seed =
        new GovernanceBoot.RatifySeed(
            epochs,
            BOOTSTRAP,
            GovRelation.ROOT,
            () -> holder,
            bestEffortInputs(),
            pp -> {},
            "test",
            (g, o) -> {});
    RatifyMonitor monitor =
        GovernanceBoot.buildRatifyMonitor(
            seed,
            governance,
            Regression_c5pp_enacted_tx_ex_units_follow_the_chain.trackerWithOnePool(
                BOOTSTRAP, true),
            null,
            validator,
            mempool);
    if (lookahead) {
      LedgerStage.followNetworkDecidedParameters(validator, follower, monitor);
    }
    monitor.seedSnapshotOutcome(
        E, new RatifyLoop.Outcome(holder, GovRelation.ROOT, List.of(), List.of()));
    monitor.applyBlock(new LedgerPoint(epochs.firstSlotOf(E), new byte[32]), new byte[0]);
    return new Rig(validator, state, holder, epochs, monitor);
  }

  private static boolean exUnitsRefused(BlockValidator v, long slot, long mem, String limit) {
    BlockValidator.BranchJudgement j =
        v.judgeBranchFromLiveTip(
            List.of(new BlockValidator.BranchBlock(slot, new byte[32], body(mem))));
    assertTrue(j.unjudgeable() == null, "judged: " + j.unjudgeable());
    return j.phase1().stream().anyMatch(d -> d.contains("ExUnitsTooBigUTxO") && d.contains(limit));
  }

  private static boolean exUnitsRefused(BlockValidator v, long slot, long mem) {
    return exUnitsRefused(v, slot, mem, "");
  }

  private static byte[] zeroThresholds() {
    CborWriter w = new CborWriter().writeMapHeader(2);
    w.writeUInt(25).writeArrayHeader(5);
    for (int i = 0; i < 5; i++) {
      w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
    }
    w.writeUInt(26).writeArrayHeader(10);
    for (int i = 0; i < 10; i++) {
      w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
    }
    return w.toByteArray();
  }

  /** maxTxExUnits (update key 20) raised to {@code mem}. */
  private static GovAction raise(long mem) {
    byte[] update =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20)
            .writeArrayHeader(2)
            .writeUInt(mem)
            .writeUInt(10_000_000_000L)
            .toByteArray();
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  private static java.util.function.LongFunction<Inputs> bestEffortInputs() {
    return epoch ->
        new Inputs(
            new DRepStakeDistribution(Map.of()),
            cred -> false,
            List.of(
                new GovernanceEnactment.SpoStake(
                    Credential.keyHash(filled(28, 0x51)),
                    1_000_000L,
                    com.zw3rk.bean.ledger.conway.VoteTally.DefaultVote.ABSTAIN)),
            1_000_000L,
            new CommitteeState(List.of(), Ratio.ZERO, false, true),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);
  }

  private static ProposalProcedure procedure(GovAction action) {
    return new ProposalProcedure(0, new byte[0], action);
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static final WitnessSet.PlutusScript VALIDATOR_V3 =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  private static final byte[] SEED = filled(32, 0x42);
  private static final Transaction.Input INPUT = new Transaction.Input(filled(32, 0x0A), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x0C), 0);

  private static Map<Transaction.Input, UtxoEntry> baseView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    Credential scriptCred = Credential.scriptHash(VALIDATOR_V3.scriptHash());
    Credential keyCred = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    view.put(INPUT, new UtxoEntry(20_000_000L, scriptCred, MultiAsset.EMPTY));
    view.put(COLLATERAL, new UtxoEntry(50_000_000L, keyCred, MultiAsset.EMPTY));
    return view;
  }

  private static ConwayBlockBody body(long mem) {
    byte[] txId = Blake2b.hash256(new byte[] {(byte) (mem & 0x7f), 2});
    Transaction tx =
        new Transaction(
            txId,
            List.of(INPUT),
            List.of(new Transaction.Output(keyAddress(), Transaction.Value.ada(10_000_000L))),
            10_000_000L,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of());
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(),
            List.of(),
            List.of(),
            List.of(VALIDATOR_V3),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, mem, STEPS)));
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), ws, filled(10, 0), null, true)));
  }

  private static byte[] keyAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
