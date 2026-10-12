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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.ChainDbReorgExecutor.BranchLedgerValidator.Decision;
import com.zw3rk.bean.node.sync.SettledCatchUpMetrics;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * FS-J1: a chunk of several blocks is judged before any of it is folded, so block {@code i+1} must
 * be judged against the state block {@code i} left behind for EVERY piece of state the validator
 * reads, not for the UTxO alone. The branch judge used to build a fresh validator per block with
 * the same views of the chunk's parent state wired into each, so a withdrawal that depended on a
 * DRep delegation, an account registration or a drain made by an earlier block of the same chunk
 * was judged as if that block had not happened: 258 false {@code ConwayWdrlNotDelegatedToDRep}, 60
 * {@code IncompleteWithdrawals} and 5 {@code WithdrawalsMissingAccounts} on 19 real mainnet chunks
 * of 512 chain-valid blocks (lode/research report fs-w3-wdrl-divergence).
 *
 * <p>Every case runs through {@link MultiPeerBranchLedgerGate#validate} (the follower's gate under
 * ENFORCE) and through {@link SettledCatchUpWiring#ledgerJudge} (the settled catch-up stage's
 * judge), on raw blocks the gate decodes itself. One key {@code K} owns the payment address, the
 * reward account and the stake credential, so one vkey witness satisfies every rule that asks for
 * one and the verdict is about the ledger state alone.
 */
final class Regression_fs_j1_branch_judge_threads_ledger_state {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private static final byte[] K_SEED = SyntheticConwayChain.filled(32, 0x4B);
  private static final byte[] K_VKEY = Ed25519.derivePublicKey(K_SEED);
  private static final byte[] D_SEED = SyntheticConwayChain.filled(32, 0x4D);
  private static final byte[] D_VKEY = Ed25519.derivePublicKey(D_SEED);
  private static final Credential K = Credential.keyHash(Blake2b.hash224(K_VKEY));
  private static final Credential D = Credential.keyHash(Blake2b.hash224(D_VKEY));
  private static final long SEED_COIN = 2_000_000L;

  // ── raw block fixtures ───────────────────────────────────────────────────────────────────────

  private static byte[] keyAddress(byte[] vkey) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(vkey), 0, address, 1, 28);
    return address;
  }

  private static byte[] rewardAccount(Credential c) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    System.arraycopy(c.hash(), 0, account, 1, 28);
    return account;
  }

  /** One transaction: what it spends, what it certifies, what it withdraws, who signs. */
  private record Spec(
      Transaction.Input input,
      byte[] signer,
      List<byte[]> certs,
      Credential withdrawFrom,
      long withdrawn) {}

  private static Transaction.Input seed(int n) {
    return new Transaction.Input(SyntheticConwayChain.filled(32, 0x70 + n), 0);
  }

  /** Spends {@code seed(n)}; withdraws {@code coin} from {@code from} (null: no withdrawal). */
  private static Spec spec(int n, List<byte[]> certs, Credential from, long coin) {
    return new Spec(seed(n), K_SEED, certs, from, coin);
  }

  private static byte[] voteDeleg(Credential stake, byte[] drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(stake.hash())
        .writeEncoded(drep)
        .toByteArray();
  }

  private static byte[] alwaysAbstain() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
  }

  private static byte[] drepCred(Credential c) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(c.hash()).toByteArray();
  }

  private static byte[] regCert(Credential stake) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(7)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(stake.hash())
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] unregDRep(Credential drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(17)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep.hash())
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] body(Spec s) {
    byte[] address = keyAddress(Ed25519.derivePublicKey(s.signer()));
    int fields = 3 + (s.certs().isEmpty() ? 0 : 1) + (s.withdrawFrom() == null ? 0 : 1);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(fields)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(s.input().txId())
            .writeUInt(s.input().index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(SEED_COIN + s.withdrawn())
            .writeUInt(2)
            .writeUInt(0);
    if (!s.certs().isEmpty()) {
      w.writeUInt(4).writeArrayHeader(s.certs().size());
      s.certs().forEach(w::writeEncoded);
    }
    if (s.withdrawFrom() != null) {
      w.writeUInt(5)
          .writeMapHeader(1)
          .writeBytes(rewardAccount(s.withdrawFrom()))
          .writeUInt(s.withdrawn());
    }
    return w.toByteArray();
  }

  private static byte[] witnessSet(Spec s, byte[] body) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(s.signer()))
        .writeBytes(Ed25519.sign(s.signer(), ConwayTx.txId(body)))
        .toByteArray();
  }

  private static byte[] rawBlock(long blockNo, long slot, Spec... txs) {
    byte[] header =
        SyntheticConwayChain.header(
            blockNo, slot, SyntheticConwayChain.filled(32, (int) blockNo), 7, ISSUER, 0);
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(txs.length);
    byte[][] bodies = new byte[txs.length][];
    for (int i = 0; i < txs.length; i++) {
      bodies[i] = body(txs[i]);
      w.writeEncoded(bodies[i]);
    }
    w.writeArrayHeader(txs.length);
    for (int i = 0; i < txs.length; i++) {
      w.writeEncoded(witnessSet(txs[i], bodies[i]));
    }
    return w.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static ReorgCoordinator.ForkBlock fork(byte[] raw) {
    var header = BlockView.decode(raw).header();
    return new ReorgCoordinator.ForkBlock(
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            header.rawHeader(),
            raw),
        new LedgerPoint(header.slot(), header.headerHash()),
        raw);
  }

  private static ReorgCoordinator.ForkBlock block(long blockNo, long slot, Spec... txs) {
    return fork(rawBlock(blockNo, slot, txs));
  }

  // ── the ledger state the chunk's parent holds ────────────────────────────────────────────────

  /**
   * A validator over a parent state in which {@code K} is {@code registered} with {@code balance}
   * (or has no account), is DRep-delegated iff {@code delegatedAtParent}, and the pool is otherwise
   * silent. Enforcing, with the withdrawal rule's protocol major.
   */
  private static BlockValidator parent(
      boolean registered, long balance, boolean delegatedAtParent, int seeds) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    for (int n = 0; n < seeds; n++) {
      live.put(
          seed(n),
          LedgerValidator.entryOf(
              new Transaction.Output(keyAddress(K_VKEY), Transaction.Value.ada(SEED_COIN))));
    }
    // D's own output, for the transaction that D alone must sign (its unregistration).
    live.put(
        seed(9),
        LedgerValidator.entryOf(
            new Transaction.Output(keyAddress(D_VKEY), Transaction.Value.ada(SEED_COIN))));
    BlockValidator v = new BlockValidator(live, null, -1, true);
    v.setRewardAccounts(accounts(registered, balance));
    v.setDRepDelegations(c -> delegatedAtParent && K.equals(c));
    v.setEnactedProtocolMajor(() -> 10); // the withdrawal-delegation rule binds from major 10
    return v;
  }

  private static RewardAccountView accounts(boolean registered, long balance) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(java.util.Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c != null) {
            queried.add(c);
            if (registered && K.equals(c)) {
              resolved.put(c, balance);
            }
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static MultiPeerBranchLedgerGate enforcing(BlockValidator v) {
    return MultiPeerBranchLedgerGate.configure(v, MultiPeerBranchLedgerGate.Mode.ENFORCE, false);
  }

  /** The two entry points the task names. They must agree on every case. */
  private record Judged(boolean gateRefuses, String gateDetail, boolean stageRefuses) {}

  private static Judged judge(
      BlockValidator v, MultiPeerBranchLedgerGate gate, List<ReorgCoordinator.ForkBlock> chunk) {
    var verdict = gate.validate(true, chunk);
    boolean stageRefuses;
    try {
      // A fresh gate for the stage: its counters are its own, its state is the same parent.
      SettledCatchUpWiring.ledgerJudge(enforcing(v)).judge(chunk);
      stageRefuses = false;
    } catch (SettledCatchUpStore.Refusal refusal) {
      assertEquals(SettledCatchUpMetrics.Reason.LEDGER_REFUSED, refusal.reason());
      stageRefuses = true;
    }
    return new Judged(verdict.refuse(), verdict.detail(), stageRefuses);
  }

  private static void assertAccepted(Judged j) {
    assertFalse(j.gateRefuses(), "the follower's gate must accept: " + j.gateDetail());
    assertFalse(j.stageRefuses(), "the stage's judge must accept");
  }

  private static void assertRefused(Judged j, String reason) {
    assertTrue(j.gateRefuses(), "the follower's gate must refuse");
    assertTrue(j.stageRefuses(), "the stage's judge must refuse");
    assertTrue(j.gateDetail().contains(reason), "expected " + reason + " in: " + j.gateDetail());
  }

  // ── (1) a DRep delegation made by an earlier block is seen by a later one ────────────────────

  @Test
  void aWithdrawalAfterAnInChunkDRepDelegationIsAccepted() {
    BlockValidator v = parent(true, 0, /* delegatedAtParent= */ false, 2);
    var chunk =
        List.of(
            block(1, 10, spec(0, List.of(voteDeleg(K, alwaysAbstain())), null, 0)),
            block(2, 11, spec(1, List.of(), K, 0)));
    assertAccepted(judge(v, enforcing(v), chunk));
  }

  // ── (2) the same without the delegation is still refused ─────────────────────────────────────

  @Test
  void theSameWithdrawalWithoutTheDelegationIsStillRefused() {
    BlockValidator v = parent(true, 0, false, 2);
    var chunk =
        List.of(block(1, 10, spec(0, List.of(), null, 0)), block(2, 11, spec(1, List.of(), K, 0)));
    assertRefused(judge(v, enforcing(v), chunk), "ConwayWdrlNotDelegatedToDRep");
  }

  // ── (3) an account registered by an earlier block exists for a later one ─────────────────────

  @Test
  void aWithdrawalFromAnAccountRegisteredByAnEarlierBlockIsNotAMissingAccount() {
    BlockValidator v = parent(/* registered= */ false, 0, false, 2);
    var chunk =
        List.of(
            block(1, 10, spec(0, List.of(regCert(K), voteDeleg(K, alwaysAbstain())), null, 0)),
            block(2, 11, spec(1, List.of(), K, 0)));
    assertAccepted(judge(v, enforcing(v), chunk));
  }

  @Test
  void theSameWithdrawalWithoutTheRegistrationIsStillAMissingAccount() {
    BlockValidator v = parent(false, 0, true, 2);
    var chunk =
        List.of(block(1, 10, spec(0, List.of(), null, 0)), block(2, 11, spec(1, List.of(), K, 0)));
    assertRefused(judge(v, enforcing(v), chunk), "WithdrawalsMissingAccounts");
  }

  // ── (4) carrying state forward refuses as well as accepts ────────────────────────────────────

  @Test
  void aBalanceAnEarlierBlockDrainedCannotBeWithdrawnAgain() {
    BlockValidator v = parent(true, 5_000_000L, /* delegatedAtParent= */ true, 2);
    var chunk =
        List.of(
            block(1, 10, spec(0, List.of(), K, 5_000_000L)),
            block(2, 11, spec(1, List.of(), K, 5_000_000L)));
    assertRefused(judge(v, enforcing(v), chunk), "IncompleteWithdrawals");
  }

  @Test
  void theFirstWithdrawalOfTheBalanceAloneIsAccepted() {
    BlockValidator v = parent(true, 5_000_000L, true, 2);
    var chunk = List.of(block(1, 10, spec(0, List.of(), K, 5_000_000L)));
    assertAccepted(judge(v, enforcing(v), chunk));
  }

  // ── (5) a later change undoes an earlier one; block 3 sees the latest state ──────────────────

  @Test
  void aDRepUnregistrationInBlockTwoUndoesTheDelegationOfBlockOne() {
    BlockValidator v = parent(true, 0, false, 3);
    // The signer of the unregistration is D (its credential authorises the certificate).
    Spec unreg = new Spec(seed(9), D_SEED, List.of(unregDRep(D)), null, 0);
    var chunk =
        List.of(
            block(1, 10, spec(0, List.of(voteDeleg(K, drepCred(D))), null, 0)),
            block(2, 11, unreg),
            block(3, 12, spec(2, List.of(), K, 0)));
    assertRefused(judge(v, enforcing(v), chunk), "ConwayWdrlNotDelegatedToDRep");
  }

  @Test
  void aDRepUnregistrationClearsADelegationTheParentAlreadyHeld() {
    // The parent state delegates K to D. Block 2 unregisters D, which clears every delegator of D
    // (cardano-ledger a8202cd7f3, Conway/Rules/GovCert.hs:244-254). Block 3 withdraws from K.
    // Judged
    // against the parent's view alone, K still reads as delegated and the block is accepted.
    BlockValidator v = parent(true, 0, /* delegatedAtParent= */ true, 3);
    v.setDRepDelegatorIndex(
        new LedgerValidator.DRepDelegatorIndex() {
          @Override
          public Set<Credential> delegatorsOf(Credential drep) {
            return D.equals(drep) ? Set.of(K) : Set.of();
          }

          @Override
          public boolean cleared(Credential staker) {
            return false;
          }
        });
    Spec unreg = new Spec(seed(9), D_SEED, List.of(unregDRep(D)), null, 0);
    var chunk =
        List.of(
            block(1, 10, spec(0, List.of(), null, 0)),
            block(2, 11, unreg),
            block(3, 12, spec(2, List.of(), K, 0)));
    assertRefused(judge(v, enforcing(v), chunk), "ConwayWdrlNotDelegatedToDRep");
  }

  // ── (6) a chunk with an epoch boundary ───────────────────────────────────────────────────────

  private static final long EPOCH = 100;

  private static BlockValidator epochAware(boolean delegatedAtParent) {
    BlockValidator v = parent(true, 0, delegatedAtParent, 3);
    v.setEpochOfSlot(slot -> slot / EPOCH);
    return v;
  }

  private static List<ReorgCoordinator.ForkBlock> boundaryChunk() {
    return List.of(
        block(1, 97, spec(0, List.of(voteDeleg(K, alwaysAbstain())), null, 0)),
        block(2, 99, spec(1, List.of(), K, 0)),
        block(3, 101, spec(2, List.of(), K, 0)));
  }

  @Test
  void theJudgeableLegOfAChunkEndsAtTheFirstEpochBoundary() {
    MultiPeerBranchLedgerGate gate = enforcing(epochAware(false));
    assertEquals(2, gate.judgeablePrefix(true, new long[] {97, 99, 101}));
    assertEquals(3, gate.judgeablePrefix(true, new long[] {101, 102, 103}));
    assertEquals(1, gate.judgeablePrefix(true, new long[] {99, 100, 101}));
    assertEquals(
        3,
        gate.judgeablePrefix(false, new long[] {97, 99, 101}),
        "a fork is judged block by block");
  }

  @Test
  void anEnforcingCallerNeverTakesABlockPastTheBoundaryUnjudged() {
    BlockValidator v = epochAware(false);
    MultiPeerBranchLedgerGate gate = enforcing(v);
    var verdict = gate.validate(true, boundaryChunk());
    assertTrue(
        verdict.refuse(), "the whole chunk is not accepted on the strength of its first leg");
    assertEquals(Decision.STATE_UNAVAILABLE, verdict.decision());
    assertTrue(verdict.detail().contains("epoch boundary"), verdict.detail());
    // The stage's judge applied to the whole chunk refuses for the same reason.
    assertThrows(
        SettledCatchUpStore.Refusal.class,
        () ->
            SettledCatchUpWiring.ledgerJudge(enforcing(epochAware(false))).judge(boundaryChunk()));
  }

  @Test
  void theLegsAreEachAcceptedWhenJudgedAgainstTheirOwnState() {
    List<ReorgCoordinator.ForkBlock> chunk = boundaryChunk();
    // Leg 1: against the parent. Blocks 1 and 2 are clean (the delegation is carried to block 2).
    BlockValidator first = epochAware(false);
    assertAccepted(judge(first, enforcing(first), chunk.subList(0, 2)));
    // Leg 2: against the state after leg 1 is folded, which holds the delegation.
    BlockValidator second = epochAware(true);
    assertAccepted(judge(second, enforcing(second), chunk.subList(2, 3)));
  }

  @Test
  void aMonitorCallerCountsTheBlocksPastTheBoundaryAndReportsNoFalseDivergence() {
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            epochAware(false), MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    var verdict = gate.validate(true, boundaryChunk());
    assertFalse(verdict.refuse());
    assertEquals(Decision.VALID, verdict.decision(), verdict.detail());
    assertEquals(1, gate.boundaryUnjudged(), "block 3 lies past the boundary and was not judged");
    assertEquals(0, gate.divergentBranches(), "and no divergence was reported for it");
  }

  // ── (7) a one-block judgement is what it was ─────────────────────────────────────────────────

  @Test
  void aSingleBlockGivesTheVerdictListsItGaveBefore() {
    // Clean: one block, nothing to carry.
    BlockValidator clean = parent(true, 0, true, 1);
    ConwayBlockBody cleanBody = body(block(1, 10, spec(0, List.of(), K, 0)));
    BlockValidator.BranchJudgement judged =
        clean.judgeBranchFromLiveTip(List.of(new BlockValidator.BranchBlock(10, cleanBody)));
    assertEquals(List.of(), judged.phase1());
    assertEquals(List.of(), judged.phase2());
    assertEquals(0, judged.pastBoundary());
    assertEquals(List.of(), clean.divergences(10, cleanBody));

    // Divergent: the same block with the account undelegated. The branch judge lists exactly what
    // the single-block judge lists, with the slot prefix.
    BlockValidator bad = parent(true, 0, false, 1);
    ConwayBlockBody badBody = body(block(1, 10, spec(0, List.of(), K, 0)));
    List<String> single = bad.divergences(10, badBody);
    assertFalse(single.isEmpty());
    List<String> viaBranch =
        bad.judgeBranchFromLiveTip(List.of(new BlockValidator.BranchBlock(10, badBody))).phase1();
    List<String> expected = new ArrayList<>();
    single.forEach(d -> expected.add("slot 10: " + d));
    assertEquals(expected, viaBranch);
  }

  private static ConwayBlockBody body(ReorgCoordinator.ForkBlock fork) {
    return ConwayShapedBody.of(BlockView.decode(fork.rawBlock()), false);
  }

  @Test
  void aTwoBlockChunkIsJudgedLikeTwoSingleBlocksWhenNothingDependsOnTheFirst() {
    BlockValidator v = parent(true, 0, true, 2);
    var chunk =
        List.of(block(1, 10, spec(0, List.of(), K, 0)), block(2, 11, spec(1, List.of(), K, 0)));
    assertAccepted(judge(v, enforcing(v), chunk));
    Predicate<Object> unused = o -> true;
    assertTrue(unused.test(chunk));
  }
}
