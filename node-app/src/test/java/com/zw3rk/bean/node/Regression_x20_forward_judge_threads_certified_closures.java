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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.leios.LeiosEbReuseSet;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>X20</b>: the judge of a forward extension ({@link
 * BlockValidator#judgeBranchFromLiveTip}, the multi-peer ledger gate's path when a candidate
 * extends our tip) threaded the ranking-block bodies of a chunk and none of the Endorser Block
 * closures its blocks certify, while adopting the chunk folds both ({@link EbFoldingBlockSink}). In
 * a chunk of two or more blocks every block after a certifying one was judged on a state adoption
 * never produces: a spend of an output the closure created was reported missing, and a second spend
 * of an input the closure had spent was accepted. P10 fixed the same defect for a fork below the
 * tip.
 *
 * <p><b>The rule.</b> cardano-ledger has none: neither {@code a8202cd7f3} (the revision bean
 * follows) nor {@code cardano-ledger-conway-1.22.1.0} (what the relays run) applies an Endorser
 * Block. The Leios prototype's consensus layer does, ouroboros-consensus {@code
 * 7db3f7c02b291fc5434b56bc3ea0fbefc372ffab}: a certifying block applies the closure its parent
 * announced to the parent's state and then the block to the state after it ({@code
 * Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:596-664}); the voters validate every closure
 * transaction in full at the Endorser Block's slot ({@code LeiosVoting.hs:436-477, 514}). The owner
 * ruled on 2026-10-14 ("thread the closures"): each certified closure of a forward chunk is
 * resolved and folded before the next block is judged, as P10 does for a fork; when a closure is
 * not held, the chunk is judged only up to the block that certifies it and the rest is taken next
 * round. The live fold is never held.
 *
 * <p>Fixture: {@code a0 ← a1 ← c2} is our chain and {@code c2} is the tip; it announces Endorser
 * Block {@link #EB}. A forward chunk starts with {@code c3}, which certifies it. The closure is one
 * transaction that spends the output {@link #SETTLED} and creates {@link #closureOutput()}.
 */
final class Regression_x20_forward_judge_threads_certified_closures {

  private static final byte[] SEED = filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);
  private static final byte[] ISSUER = filled(32, 0x41);

  /** Key-locked outputs in the state at our tip. */
  private static final byte[] SETTLED = filled(32, 0x6A);

  private static final byte[] OTHER = filled(32, 0x6B);
  private static final byte[] EB = filled(32, 0x0E);
  private static final long ANNOUNCE_SLOT = 310;

  private static final ChainDbReorgExecutor.BranchLedgerValidator.Decision VALID =
      ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID;
  private static final ChainDbReorgExecutor.BranchLedgerValidator.Decision INVALID =
      ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID;
  private static final ChainDbReorgExecutor.BranchLedgerValidator.Decision UNAVAILABLE =
      ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE;

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, 8, 8);

  /** The UTxO at our tip, which the gate's validator judges a forward chunk against. */
  private final Map<Transaction.Input, UtxoEntry> live = new HashMap<>();

  private final Built a0 = leios(1, 100, filled(32, 1), null, false);
  private final Built a1 = leios(2, 200, a0.hash(), null, false);
  private final Built c2 = leios(3, ANNOUNCE_SLOT, a1.hash(), EB, false);
  private final Built c3 = leios(4, 340, c2.hash(), null, true);

  /** The closure's one transaction: spends {@link #SETTLED}, creates {@link #closureOutput()}. */
  private final byte[] closureBody = spend(SETTLED, 0, -1, 1_000);

  private final List<byte[]> closure = List.of(standalone(closureBody));

  /** What the closure store answers: the test turns holding the closure on and off. */
  private final AtomicReference<List<byte[]>> held = new AtomicReference<>(closure);

  private final List<String> fetched = new CopyOnWriteArrayList<>();
  private final AtomicReference<LeiosEbReuseSet> reuseAtTip =
      new AtomicReference<>(new LeiosEbReuseSet());

  {
    settled.put(SETTLED, 0, keyTxOut(1_000), 0);
    settled.put(OTHER, 0, keyTxOut(1_000), 0);
    live.put(new Transaction.Input(SETTLED, 0), ConwayTx.decodeTxOutEntry(keyTxOut(1_000)));
    live.put(new Transaction.Input(OTHER, 0), ConwayTx.decodeTxOutEntry(keyTxOut(1_000)));
    for (Built b : List.of(a0, a1, c2)) {
      sink.applyBlock(b.point(), b.raw());
    }
  }

  /**
   * B3 (S6-3): the gate judges a forward chunk only when the derived ledger has applied exactly
   * the chunk's parent, so a fixture whose parent is not the tip the sink was seeded with (c2)
   * seats the sink on it first: the sink rolls back to a1 and applies {@code tip} in c2's place.
   * The judged UTxO still comes from {@link #live}; the sink only answers where the derived ledger
   * stands.
   */
  private void seatDerivedLedgerOn(Built tip) {
    sink.rollbackTo(a1.point());
    sink.applyBlock(tip.point(), tip.raw());
  }

  private byte[] closureOutput() {
    return ConwayTx.txId(closureBody);
  }

  private BranchClosures closures() {
    return closures(c2, ANNOUNCE_SLOT);
  }

  /** The closure store and the announcement of {@code tip}, which announced {@link #EB}. */
  private BranchClosures closures(Built tip, long announceSlot) {
    return new BranchClosures(
        (slot, ebHash) ->
            slot == announceSlot && Arrays.equals(ebHash, EB)
                ? Optional.ofNullable(held.get())
                : Optional.empty(),
        hash ->
            Arrays.equals(hash, tip.hash())
                ? Optional.of(new EbFoldingBlockSink.Announced(announceSlot, EB))
                : Optional.empty(),
        slot -> reuseAtTip.get().copyAtOrBelow(slot), // a copy per judgement, as the sink gives
        (slot, ebHash) -> fetched.add(slot + ":" + HexFormat.of().formatHex(ebHash)));
  }

  private BlockValidator validator() {
    BlockValidator v = new BlockValidator(live, new ProtocolParams(0, 0), 0);
    v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    return v;
  }

  private MultiPeerBranchLedgerGate gate(
      MultiPeerBranchLedgerGate.Mode mode, BranchClosures branchClosures) {
    return gate(validator(), mode, branchClosures);
  }

  private MultiPeerBranchLedgerGate gate(
      BlockValidator v, MultiPeerBranchLedgerGate.Mode mode, BranchClosures branchClosures) {
    return MultiPeerBranchLedgerGate.configure(
        v, mode, false, new AnchoredBranchLedger(sink, v, null, null).withClosures(branchClosures));
  }

  private String fetchOfEb() {
    return ANNOUNCE_SLOT + ":" + HexFormat.of().formatHex(EB);
  }

  /** An enforcing gate on a node that folds closures, judging a chunk that extends {@code c2}. */
  private ChainDbReorgExecutor.BranchLedgerValidator.Verdict enforce(Built... chunk) {
    return gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures())
        .validate(c2.point(), true, forkBlocks(chunk));
  }

  // ── (−) judged on a state without the closure ───────────────────────────────────────────────

  /**
   * {@code Forker.hs:650-664}: the block after a certifying block sees the closure applied. Was
   * INVALID, "input not found in UTxO", and an enforcing node refused the network's chain.
   */
  @Test
  void aForwardChunkThatSpendsAnOutputOfItsCertifiedClosureIsValid() {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict = enforce(c3, c4);

    assertEquals(VALID, verdict.decision(), "the closure created that output: " + verdict);
    assertFalse(verdict.refuse());
  }

  /**
   * The same rule from the other side: the closure spent {@link #SETTLED}, so a later ranking block
   * cannot spend it again. Was VALID, and adoption then folded both spends.
   */
  @Test
  void aForwardChunkThatSpendsAgainAnInputItsCertifiedClosureSpentIsInvalid() {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(SETTLED, 0, -1, 400, 600));

    var verdict = enforce(c3, c4);

    assertEquals(INVALID, verdict.decision(), "the closure already spent it: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE refuses the double spend");
    assertTrue(verdict.detail().contains("input not found in UTxO"), verdict.detail());
  }

  /**
   * The P10 resolution, which the owner's ruling of 2026-10-14 applies to the forward judge: a held
   * closure is judged under the rules of a ranking block's transactions, phase-1 included ({@code
   * LeiosVoting.hs:436-477, 514} is the voters' form of it). Was VALID: the closure was not looked
   * at.
   */
  @Test
  void aCertifiedClosureTransactionThatFailsPhaseOneMakesTheChunkInvalid() {
    held.set(List.of(standalone(spend(filled(32, 0x7A), 0, -1, 1_000))));

    var verdict = enforce(c3);

    assertEquals(INVALID, verdict.decision(), "its input does not exist: " + verdict);
    assertTrue(verdict.refuse());
  }

  /**
   * The judge reports a closure transaction it refuses, and the state the next block is judged on
   * is still the one adoption produces: the fold applies a certified closure whatever bean's
   * verdict on it ({@link EbFoldingBlockSink}, "the certificate wins"; {@code Forker.hs:821-842}
   * applies it unvalidated). Here the entry is a bare body, which the fold applies as valid and the
   * judge refuses for its missing witness. The next block's spend of its output is no second
   * divergence.
   */
  @Test
  void aClosureTransactionTheJudgeRefusesIsStillFoldedForTheBlockAfterIt() {
    held.set(List.of(closureBody)); // a bare transaction body: no witness set
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict = enforce(c3, c4);

    assertEquals(INVALID, verdict.decision(), verdict.toString());
    assertTrue(verdict.detail().contains("slot " + ANNOUNCE_SLOT), verdict.detail());
    assertFalse(
        verdict.detail().contains("slot 360"),
        "the closure's output exists for the next block: " + verdict.detail());
  }

  /**
   * {@code LeiosVoting.hs:475-477}: a closure transaction is validated at the Endorser Block's
   * slot, which is its announcer's. One whose validity interval ends between the announcement and
   * the certificate is valid; one that had ended before the announcement is not.
   */
  @Test
  void aClosureTransactionIsJudgedAtTheAnnounceSlot() {
    held.set(List.of(standalone(spend(SETTLED, 0, 320, 1_000))));
    assertEquals(VALID, enforce(c3).decision(), "ttl 320 is after the announce slot 310");

    held.set(List.of(standalone(spend(SETTLED, 0, 305, 1_000))));
    assertEquals(INVALID, enforce(c3).decision(), "ttl 305 had passed at the announce slot");
  }

  /**
   * CIP-0164 work reuse, as {@link EbFoldingBlockSink} applies it: a reference our chain already
   * applied is not applied again. Its inputs are gone, so judging it would refuse a chunk the
   * adopting fold applies cleanly; the rest of the closure is still folded for the next block.
   */
  @Test
  void aReferenceOurChainAlreadyAppliedIsNotJudgedOrFoldedAgain() {
    byte[] alreadyApplied = standalone(spend(filled(32, 0x7B), 0, -1, 1_000));
    LeiosEbReuseSet atTip = new LeiosEbReuseSet();
    atTip.markFolded(150, List.of(Blake2b.hash256(alreadyApplied)));
    reuseAtTip.set(atTip);
    held.set(List.of(alreadyApplied, standalone(closureBody)));
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict = enforce(c3, c4);

    assertEquals(VALID, verdict.decision(), verdict.toString());
  }

  /**
   * The asynchronous MONITOR worker judges a forward chunk after adopting it, on the parent it
   * pinned. It judges the same state ENFORCE would, so its count is evidence for flipping the gate.
   * Was INVALID.
   */
  @Test
  void theMonitorWorkerJudgesAForwardChunkWithItsCertifiedClosure() throws Exception {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    MultiPeerBranchLedgerGate monitor = gate(MultiPeerBranchLedgerGate.Mode.MONITOR, closures());
    List<ChainDbReorgExecutor.BranchLedgerValidator.Verdict> verdicts =
        new CopyOnWriteArrayList<>();
    monitor.setAsyncVerdictSink(verdicts::add);
    try {
      monitor.enqueueMonitor(monitor.captureForMonitor(c2.point(), true, forkBlocks(c3, c4)));
      assertTrue(monitor.awaitMonitor(Duration.ofSeconds(30)), "the worker drained");
    } finally {
      monitor.close();
    }

    assertEquals(1, verdicts.size(), verdicts.toString());
    assertEquals(VALID, verdicts.get(0).decision(), verdicts.toString());
  }

  // ── A closure that is not held: judge up to the certifying block, the rest next round ────────

  /**
   * CN55 (OWNER ruling 2026-12-06, supersedes the 2026-10-14 "no hold" ruling, which adopted the
   * chunk up to and including the certifying block and let the adopting fold apply it body-only): a
   * block that certifies a closure bean does not hold is HELD, as upstream never applies a
   * certifying block without its closure ({@code Forker.hs:507-555}). The enforcing executor does
   * not adopt it, and a fetch of exactly that Endorser Block is started; once the closure is held
   * the same chunk is judged on the state the closure leaves and adopted whole.
   */
  @Test
  void anEnforcingExecutorHoldsABlockWhoseClosureIsNotHeldAndAdoptsItOnceItIs(@TempDir Path dir) {
    List<byte[]> closureHeld = held.get();
    held.set(null);
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      for (Built b : List.of(a0, a1, c2)) {
        db.addBlock(b.stored());
      }
      Map<String, ReorgCoordinator.ForkBlock> bodies = new HashMap<>();
      for (Built b : List.of(c3, c4)) {
        bodies.put(HexFormat.of().formatHex(b.hash()), b.forkBlock());
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              headers ->
                  Optional.of(
                      headers.stream()
                          .map(h -> bodies.get(HexFormat.of().formatHex(h.headerHash())))
                          .toList()));
      executor.setBranchLedgerValidator(gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures()));
      List<BlockHeader> candidate =
          List.of(a0.header(), a1.header(), c2.header(), c3.header(), c4.header());

      ChainDbReorgExecutor.ExecReport first = executor.executeReport(c2.hash(), candidate);

      assertNotEquals(ChainSelection.Outcome.SWITCHED, first.outcome(), first.toString());
      assertArrayEquals(c2.hash(), db.tip().orElseThrow().hash(), "the certifying block is held");
      assertFalse(fetched.isEmpty(), "a fetch of the closure was started");
      assertTrue(
          fetched.stream().allMatch(fetchOfEb()::equals),
          "only of the Endorser Block the chunk certifies (the pool runs one sweep per EB): "
              + fetched);

      // The fetch landed the closure: the chunk is judged with it and adopted.
      held.set(closureHeld);
      ChainDbReorgExecutor.ExecReport second = executor.executeReport(c2.hash(), candidate);

      assertEquals(ChainSelection.Outcome.SWITCHED, second.outcome(), second.toString());
      assertArrayEquals(c4.hash(), db.tip().orElseThrow().hash(), "the whole chunk, once held");
    }
  }

  /**
   * CN55 regression: a chunk whose only block certifies a closure bean does not hold is not judged
   * at all. ENFORCE refuses it as unavailable (counted as held back, not as divergent), MONITOR
   * judges nothing and never refuses. Was VALID: the chunk was judged "up to and including" the
   * certifying block, on a state the adopting fold then left without the closure.
   */
  @Test
  void aChunkOfOneCertifyingBlockWithoutItsClosureIsHeldNotJudged() {
    held.set(null);
    MultiPeerBranchLedgerGate enforcing = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures());

    var verdict = enforcing.validate(c2.point(), true, forkBlocks(c3));

    assertEquals(UNAVAILABLE, verdict.decision(), verdict.toString());
    assertTrue(verdict.refuse(), "ENFORCE does not adopt a certifying block without its closure");
    assertEquals(1, enforcing.closureHeldBackBranches());
    assertEquals(0, enforcing.divergentBranches(), "not judged is not divergent");
    assertFalse(fetched.isEmpty(), "and the closure fetch was started");

    MultiPeerBranchLedgerGate monitor = gate(MultiPeerBranchLedgerGate.Mode.MONITOR, closures());
    assertFalse(monitor.validate(c2.point(), true, forkBlocks(c3)).refuse(), "MONITOR never holds");
  }

  /** CN55 (+): the same one-block chunk, closure held, is judged and valid. */
  @Test
  void aChunkOfOneCertifyingBlockWithItsClosureIsJudged() {
    var verdict = enforce(c3);

    assertEquals(VALID, verdict.decision(), verdict.toString());
    assertFalse(verdict.refuse());
  }

  /**
   * A direct caller that does not cut the chunk (the executor and the settled stage do) is not
   * handed a verdict on blocks that were not judged: ENFORCE refuses as unavailable and counts the
   * chunk as held back, and nothing of it is called divergent. Was INVALID, a divergence of the
   * network's chain.
   */
  @Test
  void aDirectEnforcingCallOnAChunkPastAClosureThatIsNotHeldIsUnavailable() {
    held.set(null);
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    MultiPeerBranchLedgerGate enforcing = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures());

    var verdict = enforcing.validate(c2.point(), true, forkBlocks(c3, c4));

    assertEquals(UNAVAILABLE, verdict.decision(), verdict.toString());
    assertTrue(verdict.refuse(), "ENFORCE does not adopt what it did not judge");
    assertEquals(1, enforcing.closureHeldBackBranches());
    assertEquals(0, enforcing.divergentBranches(), "not judged is not divergent");
  }

  /**
   * The cut the executor and the settled stage ask the gate for, on the fetched chunk: up to the
   * certifying block (a leg of at least one block, CN55: the held block itself is then refused by
   * the judge) when its closure is not held, the whole chunk when it is, and the slot cut alone on
   * a node that folds no closures.
   */
  @Test
  void theCutOfAFetchedForwardChunkEndsAtABlockWhoseClosureIsNotHeld() {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    List<ReorgCoordinator.ForkBlock> chunk = forkBlocks(c3, c4);
    MultiPeerBranchLedgerGate enforcing = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures());

    assertEquals(2, enforcing.judgeablePrefix(chunk), "held: the whole chunk");
    assertEquals(
        2,
        enforcing.prefixDecodedViewCountForTest(),
        "S8-R5-C1: judgeablePrefix caches the decoded BlockViews for the cut prefix");
    assertEquals(VALID, enforcing.validate(c2.point(), true, chunk).decision());
    assertEquals(
        0,
        enforcing.prefixDecodedViewCountForTest(),
        "S8-R5-C1: decodeBranch consumes and removes the cached BlockViews instead of re-decoding");
    assertTrue(fetched.isEmpty(), "a held closure is not fetched");

    held.set(null);
    assertEquals(1, enforcing.judgeablePrefix(chunk), "not held: a leg of one, the held block");
    assertEquals(List.of(fetchOfEb()), fetched, "and a fetch of exactly that Endorser Block");
    assertEquals(
        1,
        SettledCatchUpWiring.ledgerJudge(enforcing).judgeablePrefix(chunk),
        "the settled catch-up stage cuts where the gate does");
    assertEquals(0, enforcing.closureHeldBackBranches(), "a cut is a leg, not a held branch");
    assertEquals(
        2,
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, null).judgeablePrefix(chunk),
        "no Leios fold, no closure cut");
  }

  /**
   * MONITOR never refuses. A direct monitoring call judges the chunk up to the block whose closure
   * is not held (CN55: excluding it), counts the rest as not judged, and adopts.
   */
  @Test
  void aDirectMonitoringCallJudgesUpToTheBlockWhoseClosureIsNotHeld() {
    held.set(null);
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    MultiPeerBranchLedgerGate monitor = gate(MultiPeerBranchLedgerGate.Mode.MONITOR, closures());

    var verdict = monitor.validate(c2.point(), true, forkBlocks(c3, c4));

    assertEquals(VALID, verdict.decision(), verdict.toString());
    assertFalse(verdict.refuse());
    assertEquals(1, monitor.closureHeldBackBranches(), "the block after it was not judged");
    assertEquals(0, monitor.divergentBranches());
  }

  /**
   * The closure of the first block of a chunk whose parent, our tip, is the last block of the epoch
   * before. It was voted on in that epoch ({@code LeiosVoting.hs:436-477}) and is applied on the
   * parent's state before the block's fold crosses the boundary ({@code Forker.hs:596-664}), so it
   * is judged under that epoch's rules; the block after it under the new epoch's. Here the new
   * epoch charges a fee the fixture's transactions (fee 0) do not pay. The chunk of two blocks is
   * judged by a monitoring gate: an enforcing one does not judge past that first block (see {@link
   * #aDirectEnforcingCallPastAFirstBlocksClosureOfTheEpochBeforeIsUnavailable}).
   */
  @Test
  void theClosureOfAFirstBlockAnnouncedInTheEpochBeforeIsJudgedInThatEpoch() {
    long boundary = boundary();
    Built tip = leios(3, boundary - 1, a1.hash(), EB, false);
    Built certifier = leios(4, boundary + 10, tip.hash(), null, true);
    Built next =
        leios(
            5, boundary + 20, certifier.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    seatDerivedLedgerOn(tip);
    BlockValidator v = validator();
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    v.scheduleProtocolParams(
        preview.epochOf(boundary),
        new ProtocolParams(1_000, 1_000),
        com.zw3rk.bean.ledger.conway.Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
    MultiPeerBranchLedgerGate enforcing =
        gate(v, MultiPeerBranchLedgerGate.Mode.ENFORCE, closures(tip, boundary - 1));

    var alone = enforcing.validate(tip.point(), true, forkBlocks(certifier));
    assertEquals(VALID, alone.decision(), "judged under the epoch it was voted in: " + alone);

    MultiPeerBranchLedgerGate monitoring =
        gate(v, MultiPeerBranchLedgerGate.Mode.MONITOR, closures(tip, boundary - 1));
    var withNext = monitoring.validate(tip.point(), true, forkBlocks(certifier, next));
    assertEquals(INVALID, withNext.decision(), "the new epoch's fee applies to the next block");
    assertFalse(withNext.refuse(), "MONITOR never refuses");
    assertTrue(withNext.detail().contains("slot " + (boundary + 20)), withNext.detail());
    assertFalse(
        withNext.detail().contains("input not found"),
        "the closure's output is there for the next block: " + withNext.detail());
  }

  // ── The first block's closure of the epoch before: that block is a leg of its own ───────────

  /**
   * The b286 review's finding 1. The closure of a chunk's first block, announced in the epoch
   * before it, is judged in a leg of its own in that epoch (above), and only its UTxO effect was
   * carried into the leg of the blocks after it. Their account, certificate and governance views
   * are those of our tip, without the closure's registrations, drains and certificates, while the
   * fold that adopts the block applies the closure first ({@code Forker.hs:596-664}). Here the
   * closure registers {@link #K} and the next block withdraws from {@code K}'s reward account,
   * which bean judges against the registered accounts ({@code Conway/Rules/Ledger.hs:390-398}; the
   * withdrawal rule of the FS-J1 regression). The cut ends at that first block: it is judged alone,
   * adopted, and the rest is judged next round on the state its adoption leaves. Was 2 (the whole
   * chunk), and the chunk was then refused.
   */
  @Test
  void theCutOfAFetchedForwardChunkEndsAtAFirstBlockWhoseClosureIsOfTheEpochBefore() {
    EpochCrossing x = epochCrossing();
    List<ReorgCoordinator.ForkBlock> chunk = forkBlocks(x.certifier(), x.next());
    MultiPeerBranchLedgerGate enforcing = gate(x.validator(), ENFORCE, x.closures());

    assertEquals(1, enforcing.judgeablePrefix(chunk), "the first block is a leg of its own");
    assertEquals(
        1,
        SettledCatchUpWiring.ledgerJudge(enforcing).judgeablePrefix(chunk),
        "the settled catch-up stage cuts where the gate does");
    assertTrue(fetched.isEmpty(), "the closure is held: nothing to fetch");
    assertEquals(0, enforcing.closureHeldBackBranches(), "a cut is a leg, not a held branch");
  }

  /**
   * A direct enforcing caller that does not cut the chunk is not handed a verdict on blocks judged
   * without the closure's account effects: ENFORCE refuses as unavailable, and nothing of the chunk
   * is called divergent. Was INVALID, a false {@code WithdrawalsMissingAccounts} on the network's
   * chain.
   */
  @Test
  void aDirectEnforcingCallPastAFirstBlocksClosureOfTheEpochBeforeIsUnavailable() {
    EpochCrossing x = epochCrossing();
    MultiPeerBranchLedgerGate enforcing = gate(x.validator(), ENFORCE, x.closures());

    var verdict = enforcing.validate(x.tip().point(), true, forkBlocks(x.certifier(), x.next()));

    assertEquals(UNAVAILABLE, verdict.decision(), verdict.toString());
    assertTrue(verdict.refuse(), "ENFORCE does not adopt what it did not judge");
    assertFalse(verdict.detail().contains("WithdrawalsMissingAccounts"), verdict.detail());
    assertEquals(0, enforcing.divergentBranches(), "not judged is not divergent");
    assertEquals(0, enforcing.closureHeldBackBranches(), "the closure is held");
  }

  /**
   * The executor's path, end to end: the block that certifies the closure of the epoch before is
   * judged and adopted alone, nothing is held, and the next round judges the block after it on the
   * state the adoption left, in which {@code K} is registered. Its withdrawal is VALID. Was
   * REJECTED_INVALID on every attempt, and an enforcing node stopped at that block.
   */
  @Test
  void anEnforcingExecutorAdoptsAFirstBlockWhoseClosureIsOfTheEpochBeforeAloneAndTheRestNextRound(
      @TempDir Path dir) {
    EpochCrossing x = epochCrossing();
    MultiForkUtxoSink sinkAtTip =
        new MultiForkUtxoSink(
            new MultiForkUtxo(new MemorySettled(), "main"), "main", null, null, 8, 8);
    for (Built b : List.of(a0, a1, x.tip())) {
      sinkAtTip.applyBlock(b.point(), b.raw());
    }
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      for (Built b : List.of(a0, a1, x.tip())) {
        db.addBlock(b.stored());
      }
      Map<String, ReorgCoordinator.ForkBlock> bodies = new HashMap<>();
      for (Built b : List.of(x.certifier(), x.next())) {
        bodies.put(HexFormat.of().formatHex(b.hash()), b.forkBlock());
      }
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sinkAtTip),
              headers ->
                  Optional.of(
                      headers.stream()
                          .map(h -> bodies.get(HexFormat.of().formatHex(h.headerHash())))
                          .toList()));
      executor.setBranchLedgerValidator(
          MultiPeerBranchLedgerGate.configure(
              x.validator(),
              ENFORCE,
              false,
              new AnchoredBranchLedger(sinkAtTip, x.validator(), null, null)
                  .withClosures(x.closures())));
      List<BlockHeader> candidate =
          List.of(
              a0.header(),
              a1.header(),
              x.tip().header(),
              x.certifier().header(),
              x.next().header());

      ChainDbReorgExecutor.ExecReport first = executor.executeReport(x.tip().hash(), candidate);

      assertEquals(ChainSelection.Outcome.SWITCHED, first.outcome(), first.toString());
      assertEquals(1, first.chunkBlocks(), "the certifying block is a leg of its own");
      assertArrayEquals(x.certifier().hash(), db.tip().orElseThrow().hash());

      // What the adopting fold of the certifying block left: its closure applied, K registered.
      live.remove(new Transaction.Input(SETTLED, 0));
      live.put(
          new Transaction.Input(ConwayTx.txId(x.registering()), 0),
          ConwayTx.decodeTxOutEntry(keyTxOut(1_000)));
      registered.add(K);
      ChainDbReorgExecutor.ExecReport second = executor.executeReport(x.tip().hash(), candidate);

      assertEquals(ChainSelection.Outcome.SWITCHED, second.outcome(), second.toString());
      assertArrayEquals(x.next().hash(), db.tip().orElseThrow().hash(), "the rest, next round");
    }
  }

  /**
   * The neighbour that must not change: a closure announced in the certifying block's own epoch is
   * judged in that block's leg, so its registration of {@code K} carries to the block after it and
   * the chunk is judged, and cut, as one piece.
   */
  @Test
  void aClosureOfTheBlocksOwnEpochCarriesItsRegistrationToTheNextBlock() {
    long boundary = boundary();
    Built tip = leios(3, boundary + 5, a1.hash(), EB, false);
    EpochCrossing x = epochCrossing(tip, boundary + 5);
    seatDerivedLedgerOn(tip);
    List<ReorgCoordinator.ForkBlock> chunk = forkBlocks(x.certifier(), x.next());
    MultiPeerBranchLedgerGate enforcing = gate(x.validator(), ENFORCE, x.closures());

    var verdict = enforcing.validate(tip.point(), true, chunk);

    assertEquals(VALID, verdict.decision(), "K is registered for the next block: " + verdict);
    assertEquals(2, enforcing.judgeablePrefix(chunk), "one leg");
  }

  /**
   * The b095 review's finding: {@link MultiPeerBranchLedgerGate#closureHeldBackBranches} was not on
   * {@code /metrics}. The gauge reads the live gate's count; the rendering is pinned in {@code
   * perf/Regression_x20_closure_held_back_is_a_metric}.
   */
  @Test
  void theMetricsGaugeReadsTheGatesClosureHeldBackCount() {
    held.set(null);
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    MultiPeerBranchLedgerGate enforcing = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures());
    enforcing.validate(c2.point(), true, forkBlocks(c3, c4));

    assertEquals(
        1, com.zw3rk.bean.node.perf.MetricsServer.GateGauges.of(enforcing).closureHeldBack());
  }

  // ── (+) the neighbours that must not change ─────────────────────────────────────────────────

  /**
   * A node whose adoption folds no closure (no Leios wire, so no {@link BranchClosures}) keeps
   * judging ranking blocks alone, which is what it then applies: the output of the closure does not
   * exist on that node.
   */
  @Test
  void aNodeThatFoldsNoClosuresJudgesAForwardChunkOnRankingBlocksAlone() {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict =
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, null)
            .validate(c2.point(), true, forkBlocks(c3, c4));

    assertEquals(INVALID, verdict.decision(), verdict.toString());
    assertTrue(verdict.detail().contains("input not found in UTxO"), verdict.detail());
    assertTrue(fetched.isEmpty());
  }

  /**
   * An Endorser Block that is announced and never certified reaches no ledger ({@code
   * Forker.hs:596-602}: a block without a certificate is an ordinary Praos block). The closure is
   * held and still not folded, so the output it would spend is still there.
   */
  @Test
  void anAnnouncedButUncertifiedEndorserBlockIsNotFoldedInAForwardChunk() {
    Built plain = leios(4, 340, c2.hash(), null, false, spend(SETTLED, 0, -1, 1_000));
    Built next = leios(5, 360, plain.hash(), null, false, spend(OTHER, 0, -1, 1_000));

    var verdict = enforce(plain, next);

    assertEquals(VALID, verdict.decision(), verdict.toString());
    assertTrue(fetched.isEmpty(), "nothing certified, nothing to fetch");
  }

  /**
   * The mainnet path. A Conway block has no Leios header fields, so a gate that judges closures
   * returns for a Conway forward chunk exactly what a gate without them returns, and the closure
   * store, the announcement lookup, the reuse set and the fetch are never consulted.
   */
  @Test
  void aConwayForwardChunkIsJudgedExactlyAsBefore() {
    Built b0 = conway(0, 100, new byte[0], 1);
    Built b1 = conway(1, 200, b0.hash(), 2);
    Built good = conway(2, 301, b1.hash(), 9, spend(SETTLED, 0, -1, 400, 600));
    Built goodNext = conway(3, 400, good.hash(), 11, spend(OTHER, 0, -1, 1_000));
    Built bad = conway(2, 301, b1.hash(), 10, spend(filled(32, 0x7C), 0, -1, 1_000));
    BranchClosures untouchable =
        new BranchClosures(
            (slot, ebHash) -> {
              throw new AssertionError("a Conway chunk read the closure store");
            },
            hash -> {
              throw new AssertionError("a Conway chunk looked up an announcement");
            },
            slot -> {
              throw new AssertionError("a Conway chunk read the reuse set");
            },
            (slot, ebHash) -> {
              throw new AssertionError("a Conway chunk started a fetch");
            });

    sink.rollbackTo(LedgerPoint.GENESIS);
    for (Built b : List.of(b0, b1)) {
      sink.applyBlock(b.point(), b.raw()); // the derived ledger has applied the chunk's parent
    }
    for (List<Built> chunk : List.of(List.of(good, goodNext), List.of(bad))) {
      var before =
          gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, null)
              .validate(b1.point(), true, forkBlocks(chunk.toArray(Built[]::new)));
      var now =
          gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, untouchable)
              .validate(b1.point(), true, forkBlocks(chunk.toArray(Built[]::new)));
      assertEquals(before, now);
    }
    assertEquals(
        VALID,
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, untouchable)
            .validate(b1.point(), true, forkBlocks(good, goodNext))
            .decision());
    assertEquals(
        INVALID,
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, untouchable)
            .validate(b1.point(), true, forkBlocks(bad))
            .decision());
    assertEquals(
        2,
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, untouchable)
            .judgeablePrefix(forkBlocks(good, goodNext)),
        "a Conway chunk is cut by slots alone");
  }

  // ── Fixture ─────────────────────────────────────────────────────────────────────────────────

  private static final MultiPeerBranchLedgerGate.Mode ENFORCE =
      MultiPeerBranchLedgerGate.Mode.ENFORCE;

  /** The fixture key's stake credential: one key owns the address, the account and every rule. */
  private static final Credential K = Credential.keyHash(KEY_HASH);

  /** The stake credentials registered at our tip (each with an empty reward account). */
  private final Set<Credential> registered = ConcurrentHashMap.newKeySet();

  /** The first slot of the epoch after {@link #ANNOUNCE_SLOT}'s, on the preview schedule. */
  private static long boundary() {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    return preview.firstSlotOf(preview.epochOf(ANNOUNCE_SLOT) + 1);
  }

  /** The requests a recording {@link TickedLedgerView.Source} was asked for. */
  private static final class RecordingSource implements TickedLedgerView.Source {
    final long stateEpoch;
    final List<TickedLedgerView.Request> requests = new CopyOnWriteArrayList<>();

    RecordingSource(long stateEpoch) {
      this.stateEpoch = stateEpoch;
    }

    @Override
    public long currentEpoch() {
      return stateEpoch;
    }

    @Override
    public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
      requests.add(request);
      return Optional.empty(); // the leg abstains; only what was asked is under test
    }

    @Override
    public Set<String> poolsChangedAtBoundary(long epoch) {
      return Set.of();
    }
  }

  /**
   * Q8: the closure of a first block announced in the epoch before is applied by the fold onto the
   * parent BEFORE the epoch transition, so the ticked view of the block's leg must be asked for
   * the state after both: the request carries exactly that closure's entries.
   */
  @Test
  void anAloneClosureReachesTheTickedViewRequestOfTheBlocksLeg() {
    EpochCrossing x = epochCrossing();
    seatDerivedLedgerOn(x.tip());
    RecordingSource source =
        new RecordingSource(EpochSchedule.forNetwork("preview").epochOf(boundary() - 1));
    x.validator().setTickedLedger(source);
    List<byte[]> closure = held.get();

    gate(x.validator(), MultiPeerBranchLedgerGate.Mode.MONITOR, x.closures())
        .validate(x.tip().point(), true, forkBlocks(x.certifier(), x.next()));

    assertEquals(1, source.requests.size(), "one boundary view, for the leg of the first block");
    List<byte[]> carried = source.requests.get(0).closure();
    assertEquals(closure.size(), carried.size());
    for (int i = 0; i < closure.size(); i++) {
      assertArrayEquals(closure.get(i), carried.get(i), "entry " + i);
    }
  }

  /**
   * Q8: a closure announced in the block's own epoch is judged INSIDE the leg, on the state before
   * it; the view must not hold it too, or its effects are counted twice.
   */
  @Test
  void anInsideLegClosureIsNotInTheTickedViewRequest() {
    long boundary = boundary();
    EpochCrossing x = epochCrossing(leios(3, boundary - 1, a1.hash(), EB, false), boundary + 5);
    seatDerivedLedgerOn(x.tip());
    RecordingSource source =
        new RecordingSource(EpochSchedule.forNetwork("preview").epochOf(boundary - 1));
    x.validator().setTickedLedger(source);

    gate(x.validator(), MultiPeerBranchLedgerGate.Mode.MONITOR, x.closures())
        .validate(x.tip().point(), true, forkBlocks(x.certifier(), x.next()));

    assertEquals(1, source.requests.size(), "one boundary view, for the leg of the first block");
    assertTrue(source.requests.get(0).closure().isEmpty(), "the leg's validator applies it");
  }

  /**
   * Our tip, announcing {@link #EB}; the block that certifies it, the first of a chunk, in the
   * epoch after {@link #ANNOUNCE_SLOT}'s; the block after that, which withdraws 0 from {@code K}'s
   * reward account; the closure, whose one transaction ({@code registering}) spends {@link
   * #SETTLED} and registers {@code K}; and a validator that judges against the reward accounts of
   * {@link #registered}.
   */
  private record EpochCrossing(
      Built tip,
      Built certifier,
      Built next,
      byte[] registering,
      BlockValidator validator,
      BranchClosures closures) {}

  /** {@link EpochCrossing} with our tip the last block of the epoch before the certifying one. */
  private EpochCrossing epochCrossing() {
    long boundary = boundary();
    return epochCrossing(leios(3, boundary - 1, a1.hash(), EB, false), boundary - 1);
  }

  private EpochCrossing epochCrossing(Built tip, long announceSlot) {
    long boundary = boundary();
    byte[] registering = tx(SETTLED, regCert(K), false);
    held.set(List.of(standalone(registering)));
    Built certifier = leios(4, boundary + 10, tip.hash(), null, true);
    Built next =
        leios(
            5,
            boundary + 20,
            certifier.hash(),
            null,
            false,
            tx(ConwayTx.txId(registering), null, true));
    BlockValidator v = validator();
    v.setRewardAccounts(accountsOf(registered));
    return new EpochCrossing(tip, certifier, next, registering, v, closures(tip, announceSlot));
  }

  /** A reward-account view over {@code registered}, each account empty. */
  private static RewardAccountView accountsOf(Set<Credential> registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> balances = new HashMap<>();
        for (Credential c : credentials) {
          if (c != null) {
            queried.add(c);
            if (registered.contains(c)) {
              balances.put(c, 0L);
            }
          }
        }
        return new Accounts(queried, balances, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  /** {@code reg_cert} of {@code stake}, a key-hash credential, with a deposit of 0. */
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

  /**
   * A transaction body spending {@code (txId, 0)} into one key-locked output of 1_000, fee 0, with
   * {@code cert} when it is not null, and withdrawing 0 from {@code K}'s reward account when {@code
   * withdraws}.
   */
  private static byte[] tx(byte[] txId, byte[] cert, boolean withdraws) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3 + (cert == null ? 0 : 1) + (withdraws ? 1 : 0))
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(keyTxOut(1_000))
            .writeUInt(2)
            .writeUInt(0);
    if (cert != null) {
      w.writeUInt(4).writeArrayHeader(1).writeEncoded(cert);
    }
    if (withdraws) {
      byte[] account = new byte[29];
      account[0] = (byte) 0xE0; // testnet key-hash reward account
      System.arraycopy(KEY_HASH, 0, account, 1, 28);
      w.writeUInt(5).writeMapHeader(1).writeBytes(account).writeUInt(0);
    }
    return w.toByteArray();
  }

  private static List<ReorgCoordinator.ForkBlock> forkBlocks(Built... chunk) {
    return Arrays.stream(chunk).map(Built::forkBlock).toList();
  }

  /**
   * A transaction body spending {@code (txId, index)} into key-locked outputs of {@code coins}, fee
   * 0, with a {@code ttl} (body key 3) when it is not negative.
   */
  private static byte[] spend(byte[] txId, long index, long ttl, long... coins) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(ttl < 0 ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(index)
            .writeUInt(1)
            .writeArrayHeader(coins.length);
    for (long coin : coins) {
      w.writeEncoded(keyTxOut(coin));
    }
    w.writeUInt(2).writeUInt(0);
    if (ttl >= 0) {
      w.writeUInt(3).writeUInt(ttl);
    }
    return w.toByteArray();
  }

  private static byte[] keyTxOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(KEY_HASH, 0, address, 1, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] witnesses(byte[] txBody) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(VKEY)
        .writeBytes(Ed25519.sign(SEED, ConwayTx.txId(txBody)))
        .toByteArray();
  }

  /**
   * The standalone Dijkstra form {@code [body, witness_set, nil]}, witnessed by the fixture key.
   */
  private static byte[] standalone(byte[] txBody) {
    return TxEnvelope.dijkstra(txBody, witnesses(txBody), null);
  }

  /** A Dijkstra ranking block; {@code announces} is the announced Endorser Block hash or null. */
  private static Built leios(
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] announces,
      boolean certifies,
      byte[]... txBodies) {
    SyntheticLeiosBlocks.Built block =
        SyntheticLeiosBlocks.v2Block(
            blockNo,
            slot,
            prevHash,
            announces == null ? null : SyntheticLeiosBlocks.announcement(announces, 1_082),
            certifies,
            certifies ? SyntheticLeiosBlocks.wellFormedCertificate() : null,
            Arrays.stream(txBodies)
                .map(Regression_x20_forward_judge_threads_certified_closures::standalone)
                .toList());
    BlockView view = BlockView.decode(block.block());
    // The stored header form: [telescope index 7 (Dijkstra), #6.24(header)].
    byte[] storedHeader =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(7)
            .writeCborInCbor(view.headerCbor())
            .toByteArray();
    return built(block.block(), view.header(), storedHeader);
  }

  /** A Conway block, as the L-A1 regression builds them. */
  private static Built conway(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[]... txBodies) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      w.writeEncoded(body);
    }
    w.writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      w.writeEncoded(witnesses(body));
    }
    byte[] raw = w.writeMapHeader(0).writeArrayHeader(0).toByteArray();
    BlockHeader decoded = BlockView.decode(raw).header();
    return built(
        raw, decoded, SyntheticConwayChain.ns8Header(blockNo, slot, prevHash, vrfByte, ISSUER, 0));
  }

  private static Built built(byte[] raw, BlockHeader header, byte[] storedHeader) {
    ChainDb.Block stored =
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            storedHeader,
            raw);
    LedgerPoint point = new LedgerPoint(header.slot(), header.headerHash());
    return new Built(
        raw, header, stored, point, new ReorgCoordinator.ForkBlock(stored, point, raw));
  }

  private record Built(
      byte[] raw,
      BlockHeader header,
      ChainDb.Block stored,
      LedgerPoint point,
      ReorgCoordinator.ForkBlock forkBlock) {
    byte[] hash() {
      return header.headerHash();
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final class MemorySettled implements SettledStore {
    private final Map<UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(new UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
