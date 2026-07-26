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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.diagnostics.checkpoint.CheckpointVerifyingBlockSink.Verdict;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Attack #3 (independent adversarial gate): a VERIFY harness that cannot fail is worthless. The
 * shipped {@link CheckpointVerifyingBlockSinkTest} only proves one σ-divergence class (a checkpoint
 * that dropped a delegation); it never exercises a <b>governance-only</b> divergence, nor a σ that
 * diverges while gov matches. This regression injects <em>deliberately-wrong</em> checkpoints of
 * <b>both</b> kinds and asserts {@link CheckpointVerifyingBlockSink} flags {@link
 * Verdict#DIVERGED}, never {@link Verdict#MATCH} — so a real desync (the #149 leadership wedge for
 * σ, a wrong tabled / DRep set for gov) surfaces as a logged 🚨 DIVERGENCE and TRUST can never be
 * flipped on over it.
 *
 * <p>Each divergence is paired with a byte-exact control checkpoint that MATCHes, so the assertion
 * pins the verify comparison as the load-bearing signal (it is not "always DIVERGED").
 */
final class Regression_157_verify_flags_sigma_and_gov_divergence {

  // A settled block the fold always applies (a real point, mid-epoch on preview).
  private static final long SETTLED_SLOT = 102L;
  private static final byte[] SETTLED_HASH = hashFor(3);

  // ── governance-only divergence: σ byte-exact, gov differs by one registered DRep ───────────────

  @Test
  void verifyFlagsAGovernanceOnlyDivergenceWhileSigmaMatches() {
    List<Blk> chain = plainChain();

    // The live fold's σ + a rich gov (two registered DReps + a staker→DRep delegation) at the
    // settled point.
    Folded live = foldPlain(chain, richDelegation(/* bothDReps= */ true));
    byte[] liveSigma = LedgerStateCheckpointCodec.encode(live.sigma.ledgerState().snapshot());

    // A checkpoint that agrees on σ byte-for-byte and on the staker→DRep delegation, but OMITS the
    // second registered DRep — a gov desync isolated to the registered-DRep set. Verify must catch
    // it even though σ is identical.
    byte[] divergentGov =
        GovStateCheckpointCodec.encode(GovState.EMPTY, richDelegation(/* bothDReps= */ false));
    assertEquals(
        Verdict.DIVERGED,
        runVerify(chain, liveSigma, divergentGov, richDelegation(true)),
        "a gov state missing a registered DRep must DIVERGE even though σ is byte-exact");

    // Control: the byte-exact gov (same delegation + both DReps) MATCHes — proving the gov
    // comparison is load-bearing, not always divergent.
    byte[] matchingGov =
        GovStateCheckpointCodec.encode(GovState.EMPTY, richDelegation(/* bothDReps= */ true));
    assertEquals(
        Verdict.MATCH,
        runVerify(chain, liveSigma, matchingGov, richDelegation(true)),
        "the byte-exact gov + σ MATCHes (the verify signal is not stuck-diverged)");
  }

  @Test
  void verifyFlagsAMissingTabledProposalDivergence() {
    List<Blk> chain = plainChain();
    Folded live = foldPlain(chain, VoteDelegationState.EMPTY);
    byte[] liveSigma = LedgerStateCheckpointCodec.encode(live.sigma.ledgerState().snapshot());

    // The live gov is EMPTY; a checkpoint claiming a tabled InfoAction proposal it does not have is
    // a gov divergence (a stale/forward gov state) — verify must flag it.
    byte[] divergentGov =
        GovStateCheckpointCodec.encode(govWithOneInfoProposal(), VoteDelegationState.EMPTY);
    assertEquals(
        Verdict.DIVERGED,
        runVerifyGovSeed(chain, liveSigma, divergentGov, GovState.EMPTY, VoteDelegationState.EMPTY),
        "a checkpoint carrying a tabled proposal the live fold lacks must DIVERGE");
  }

  // ── σ divergence while gov matches: corrupt one credential's stake / a stale-epoch mark ────────

  @Test
  void verifyFlagsASigmaStakeCorruptionWhileGovMatches() {
    List<Blk> chain = plainChain();
    Folded live = foldPlain(chain, VoteDelegationState.EMPTY);
    byte[] liveGov =
        GovStateCheckpointCodec.encode(
            live.gov.govState(), live.gov.delegationState()); // matches by construction

    // A checkpoint σ that corrupts one credential's reward/stake balance — the exact shape of a
    // per-pool σ-fraction drift (#149). gov is byte-exact, so only σ diverges.
    byte[] corruptSigma = sigmaWithReward(0L, cred28(0x77), 999_999L);
    assertEquals(
        Verdict.DIVERGED,
        runVerify(chain, corruptSigma, liveGov, VoteDelegationState.EMPTY),
        "a σ with a corrupted per-credential balance must DIVERGE (the #149 wedge shape)");
  }

  @Test
  void verifyFlagsAStaleEpochMarkSetGo() {
    List<Blk> chain = plainChain();
    Folded live = foldPlain(chain, VoteDelegationState.EMPTY);
    byte[] liveGov =
        GovStateCheckpointCodec.encode(live.gov.govState(), live.gov.delegationState());

    // The live fold sits at epoch 0 (all blocks pre-boundary). A checkpoint whose mark/set/go were
    // frozen at a DIFFERENT epoch (7) is exactly a stale-rotation σ — leadership would read the
    // wrong frozen distribution. Verify must flag it.
    byte[] staleEpochSigma = sigmaAtEpoch(7L);
    assertEquals(
        Verdict.DIVERGED,
        runVerify(chain, staleEpochSigma, liveGov, VoteDelegationState.EMPTY),
        "a σ whose mark/set/go were frozen at the wrong epoch must DIVERGE");
  }

  // ── harness ────────────────────────────────────────────────────────────────────────────────

  private record Folded(LedgerStateTracker sigma, GovernanceTracker gov) {}

  /**
   * Fold the chain UP TO AND INCLUDING the settled point (the point the verify decorator compares
   * at) through a fresh σ + gov (gov seeded with {@code deleg}) — so the captured σ/gov is the
   * exact oracle the fresh boot fold holds when it crosses the settled point (blocks past it, e.g.
   * a later {@code recordBlock} tally bump, must NOT leak into the checkpoint oracle).
   */
  private static Folded foldPlain(List<Blk> chain, VoteDelegationState deleg) {
    LedgerStateTracker sigma = seededTracker();
    GovernanceTracker gov = new GovernanceTracker(GovState.EMPTY, deleg);
    BlockSink sink = new CompositeBlockSink(List.of(sigma, gov));
    for (Blk b : chain) {
      if (b.slot > SETTLED_SLOT) {
        break;
      }
      sink.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    return new Folded(sigma, gov);
  }

  /**
   * Fold the chain through a verify decorator whose checkpoint carries {@code cpSigma}/{@code
   * cpGov} at the settled point; the live gov is seeded with {@code liveDeleg}. Return the one-shot
   * verdict after the fold crosses the settled point.
   */
  private static Verdict runVerify(
      List<Blk> chain, byte[] cpSigma, byte[] cpGov, VoteDelegationState liveDeleg) {
    return runVerifyGovSeed(chain, cpSigma, cpGov, GovState.EMPTY, liveDeleg);
  }

  private static Verdict runVerifyGovSeed(
      List<Blk> chain,
      byte[] cpSigma,
      byte[] cpGov,
      GovState liveGov,
      VoteDelegationState liveDeleg) {
    LedgerStateTracker sigma = seededTracker();
    GovernanceTracker gov = new GovernanceTracker(liveGov, liveDeleg);
    BlockSink core = new CompositeBlockSink(List.of(sigma, gov));
    LedgerCheckpoint cp =
        new LedgerCheckpoint(Point.at(SETTLED_SLOT, SETTLED_HASH), cpSigma, cpGov);
    Validated validated = new Validated(cp, new LedgerPoint(SETTLED_SLOT, SETTLED_HASH));
    CheckpointVerifyingBlockSink verify =
        new CheckpointVerifyingBlockSink(core, validated, sigma, gov);
    for (Blk b : chain) {
      verify.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    return verify.verdict();
  }

  // ── gov + σ fixtures ─────────────────────────────────────────────────────────────────────────

  /** A rich vote-delegation state: a staker→DRep delegation + registered DRep set. */
  private static VoteDelegationState richDelegation(boolean bothDReps) {
    Credential drep1 = Credential.keyHash(cred28(0x50));
    Map<Credential, DRep> delegations =
        Map.of(Credential.keyHash(cred28(0x60)), new DRep.Credentialed(drep1));
    return VoteDelegationState.restore(delegations, dRepSet(bothDReps));
  }

  private static Set<Credential> dRepSet(boolean bothDReps) {
    Credential drep1 = Credential.keyHash(cred28(0x50));
    Credential drep2 = Credential.scriptHash(cred28(0x51));
    return bothDReps ? Set.of(drep1, drep2) : Set.of(drep1);
  }

  private static GovState govWithOneInfoProposal() {
    var id = new com.zw3rk.bean.ledger.conway.Governance.GovActionId(fill(32, 0x01), 0);
    var proc =
        new com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure(
            1_000L,
            rewardAccount(cred28(0x10)),
            new com.zw3rk.bean.ledger.conway.Governance.GovAction.InfoAction());
    return GovState.restore(Map.of(id, proc), Map.of(), Map.of());
  }

  private static byte[] rewardAccount(byte[] keyHash28) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0;
    System.arraycopy(keyHash28, 0, acct, 1, 28);
    return acct;
  }

  /** A σ blob seeded at {@code epoch} with a single reward balance — a controllable σ oracle. */
  private static byte[] sigmaWithReward(long epoch, byte[] cred28, long reward) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, epoch);
    ls.seedRewards(Map.of(new Credential(false, cred28), reward));
    return LedgerStateCheckpointCodec.encode(ls.snapshot());
  }

  private static byte[] sigmaAtEpoch(long epoch) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, epoch);
    return LedgerStateCheckpointCodec.encode(ls.snapshot());
  }

  // ── plain chain (no certs — so the live fold's gov is exactly its seed)
  // ─────────────────────────

  private record Blk(long slot, byte[] hash, byte[] raw) {}

  private static List<Blk> plainChain() {
    byte[] plain = conwayBlockWithTxs();
    return List.of(
        new Blk(101, hashFor(1), plain),
        new Blk(102, hashFor(3), plain), // == SETTLED_SLOT / SETTLED_HASH
        new Blk(103, hashFor(4), plain));
  }

  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  private static byte[] cred28(int b) {
    return fill(28, b);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayBlockWithTxs(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    return b.writeArrayHeader(0).writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
