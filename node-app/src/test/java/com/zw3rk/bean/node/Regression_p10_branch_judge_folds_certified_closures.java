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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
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
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>P10</b>: the judge of a fork below the tip ({@link AnchoredBranchLedger})
 * folded each candidate block's own transactions and none of the Endorser Block transactions the
 * block certifies, while adopting the block folds both ({@link EbFoldingBlockSink}). The next block
 * was judged on a state adoption never produces: a later spend of an input the closure had spent
 * was accepted, and a spend of an output the closure created was reported missing.
 *
 * <p><b>The rule.</b> cardano-ledger has none: neither {@code a8202cd7f3} (the revision bean
 * follows) nor {@code cardano-ledger-conway-1.22.1.0} (what the relays run) applies an Endorser
 * Block. The Leios prototype's consensus layer does, ouroboros-consensus {@code
 * 7db3f7c02b291fc5434b56bc3ea0fbefc372ffab}: a certifying block applies the closure its parent
 * announced to the parent's state and then the block to the state after it ({@code
 * Ouroboros/Consensus/Storage/LedgerDB/Forker.hs:596-664}); a certifying block whose parent
 * announced nothing is invalid ({@code Forker.hs:612-617}); the voters validate every closure
 * transaction in full at the Endorser Block's slot on the announcing block's state ({@code
 * LeiosVoting.hs:436-477, 514}). The owner ruled on 2026-10-13 that bean's branch judge folds a
 * closure it holds under the rules of a ranking block's transactions, and that a branch whose
 * closure it does not hold is not judged and not adopted until a bounded fetch has brought it.
 *
 * <p>Fixture: {@code a0 ← a1 ← own2} is our chain; candidates fork at {@code a1}. {@code c2}
 * announces Endorser Block {@link #EB}, {@code c3} certifies it. Its closure is one transaction
 * that spends the settled output {@link #SETTLED} and creates {@link #closureOutput()}.
 */
final class Regression_p10_branch_judge_folds_certified_closures {

  private static final byte[] SEED = filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);
  private static final byte[] ISSUER = filled(32, 0x41);

  /** Key-locked outputs in the settled base, so present at every ancestor below. */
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

  private final Built a0 = leios(1, 100, filled(32, 1), null, false);
  private final Built a1 = leios(2, 200, a0.hash(), null, false);
  private final Built own2 = leios(3, 300, a1.hash(), null, false, spend(OTHER, 0, -1, 1_000));

  /** The closure's one transaction: spends {@link #SETTLED}, creates {@link #closureOutput()}. */
  private final byte[] closureBody = spend(SETTLED, 0, -1, 1_000);

  private final List<byte[]> closure = List.of(standalone(closureBody));

  private final Built c2 = leios(3, ANNOUNCE_SLOT, a1.hash(), EB, false);
  private final Built c3 = leios(4, 340, c2.hash(), null, true);

  /** What the closure store answers: the test turns holding the closure on and off. */
  private final AtomicReference<List<byte[]>> held = new AtomicReference<>(closure);

  private final List<String> fetched = new ArrayList<>();
  private final AtomicReference<EbFoldingBlockSink.Announced> anchorAnnounces =
      new AtomicReference<>();
  private final AtomicReference<LeiosEbReuseSet> reuseAtAnchor =
      new AtomicReference<>(new LeiosEbReuseSet());

  {
    settled.put(SETTLED, 0, keyTxOut(1_000), 0);
    settled.put(OTHER, 0, keyTxOut(1_000), 0);
    for (Built b : List.of(a0, a1, own2)) {
      sink.applyBlock(b.point(), b.raw());
    }
  }

  private byte[] closureOutput() {
    return ConwayTx.txId(closureBody);
  }

  private BranchClosures closures() {
    return new BranchClosures(
        (slot, ebHash) ->
            slot == ANNOUNCE_SLOT && Arrays.equals(ebHash, EB)
                ? Optional.ofNullable(held.get())
                : Optional.empty(),
        hash ->
            Arrays.equals(hash, a1.hash())
                ? Optional.ofNullable(anchorAnnounces.get())
                : Optional.empty(),
        slot -> reuseAtAnchor.get().copyAtOrBelow(slot), // a copy per judgement, as the sink gives
        (slot, ebHash) -> fetched.add(slot + ":" + java.util.HexFormat.of().formatHex(ebHash)));
  }

  private static BlockValidator validator() {
    BlockValidator v = new BlockValidator(new HashMap<>(), new ProtocolParams(0, 0), 0);
    v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    return v;
  }

  private MultiPeerBranchLedgerGate gate(
      MultiPeerBranchLedgerGate.Mode mode, BranchClosures branchClosures) {
    BlockValidator v = validator();
    return MultiPeerBranchLedgerGate.configure(
        v, mode, false, new AnchoredBranchLedger(sink, v, null, null).withClosures(branchClosures));
  }

  /** An enforcing gate on a node that folds closures, judging a fork at {@code a1}. */
  private ChainDbReorgExecutor.BranchLedgerValidator.Verdict enforce(Built... candidate) {
    return gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures())
        .validate(a1.point(), false, Arrays.stream(candidate).map(Built::forkBlock).toList());
  }

  // ── (−) judged on a state without the closure ───────────────────────────────────────────────

  /**
   * {@code Forker.hs:650-664}: the block after a certifying block sees the closure applied. Was
   * INVALID, "input not found in UTxO", and an enforcing node stayed on its shorter chain.
   */
  @Test
  void aBranchThatSpendsAnOutputItsCertifiedClosureCreatedIsValid() {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict = enforce(c2, c3, c4);

    assertEquals(VALID, verdict.decision(), "the closure created that output: " + verdict);
    assertFalse(verdict.refuse());
  }

  /**
   * The same rule from the other side: the closure spent {@link #SETTLED}, so a later ranking block
   * cannot spend it again. Was VALID, and adoption then folded both spends.
   */
  @Test
  void aBranchThatSpendsAgainAnInputItsCertifiedClosureSpentIsInvalid() {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(SETTLED, 0, -1, 400, 600));

    var verdict = enforce(c2, c3, c4);

    assertEquals(INVALID, verdict.decision(), "the closure already spent it: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE refuses the double spend");
    assertTrue(verdict.detail().contains("input not found in UTxO"), verdict.detail());
  }

  /**
   * Owner ruling of 2026-10-13: a held closure is judged under the rules of a ranking block's
   * transactions, phase-1 included ({@code LeiosVoting.hs:436-477, 514} is the voters' form of it).
   * Was VALID: the closure was not looked at.
   */
  @Test
  void aCertifiedClosureTransactionThatFailsPhaseOneMakesTheBranchInvalid() {
    held.set(List.of(standalone(spend(filled(32, 0x7A), 0, -1, 1_000))));

    var verdict = enforce(c2, c3);

    assertEquals(INVALID, verdict.decision(), "its input does not exist: " + verdict);
    assertTrue(verdict.refuse());
  }

  // ── (+) the neighbours that must not change ─────────────────────────────────────────────────

  /**
   * An Endorser Block that is announced and never certified reaches no ledger ({@code
   * Forker.hs:596-602}: a block without a certificate is an ordinary Praos block). The closure is
   * held and still not folded, so the settled output is unspent.
   */
  @Test
  void anAnnouncedButUncertifiedEndorserBlockIsNotFolded() {
    Built plain = leios(4, 340, c2.hash(), null, false, spend(SETTLED, 0, -1, 1_000));

    var verdict = enforce(c2, plain);

    assertEquals(VALID, verdict.decision(), verdict.toString());
    assertTrue(fetched.isEmpty(), "nothing certified, nothing to fetch");
  }

  /**
   * The mainnet path. A Conway block has no Leios header fields, so a gate that judges closures
   * shows the per-block judge the very same blocks, in the same order, as one that does not, and
   * returns the same answers; the closure store, the reuse set and the fetch are never consulted.
   */
  @Test
  void aConwayBranchIsJudgedExactlyAsBefore() {
    MemorySettled conwaySettled = new MemorySettled();
    conwaySettled.put(SETTLED, 0, keyTxOut(1_000), 0);
    MultiForkUtxoSink conwaySink =
        new MultiForkUtxoSink(new MultiForkUtxo(conwaySettled, "main"), "main", null, null, 8, 8);
    Built b0 = conway(0, 100, new byte[0], 1);
    Built b1 = conway(1, 200, b0.hash(), 2);
    byte[] ownSpend = spend(SETTLED, 0, -1, 1_000);
    Built ours = conway(2, 300, b1.hash(), 3, ownSpend);
    for (Built b : List.of(b0, b1, ours)) {
      conwaySink.applyBlock(b.point(), b.raw());
    }
    Built good = conway(2, 301, b1.hash(), 9, spend(SETTLED, 0, -1, 400, 600));
    Built goodNext = conway(3, 400, good.hash(), 11);
    Built bad = conway(2, 301, b1.hash(), 10, spend(ConwayTx.txId(ownSpend), 0, -1, 1_000));
    BranchClosures untouchable =
        new BranchClosures(
            (slot, ebHash) -> {
              throw new AssertionError("a Conway branch read the closure store");
            },
            hash -> {
              throw new AssertionError("a Conway branch looked up an announcement");
            },
            slot -> {
              throw new AssertionError("a Conway branch read the reuse set");
            },
            (slot, ebHash) -> {
              throw new AssertionError("a Conway branch started a fetch");
            });

    for (List<Built> branch : List.of(List.of(good, goodNext), List.of(bad))) {
      List<BlockValidator.BranchBlock> blocks =
          branch.stream()
              .map(
                  b -> {
                    BlockView view = BlockView.decode(b.raw());
                    return new BlockValidator.BranchBlock(
                        b.point().slot(),
                        b.hash(),
                        ConwayShapedBody.of(view),
                        BranchClosures.linkOf(view));
                  })
              .toList();
      blocks.forEach(b -> assertNull(b.leios(), "a Conway block has no Leios fields"));
      List<BlockValidator.BranchBlock> shownBefore = new ArrayList<>();
      List<BlockValidator.BranchBlock> shownNow = new ArrayList<>();
      BlockValidator v = validator();
      AnchoredBranchLedger.Outcome before =
          new AnchoredBranchLedger(conwaySink, v, null, null)
              .judge(
                  b1.point(),
                  blocks,
                  v.epochOfSlot(),
                  (fork, block) ->
                      shownBefore.add(block) && fork.check(block.slot(), block.body()));
      AnchoredBranchLedger.Outcome now =
          new AnchoredBranchLedger(conwaySink, v, null, null)
              .withClosures(untouchable)
              .judge(
                  b1.point(),
                  blocks,
                  v.epochOfSlot(),
                  (fork, block) -> shownNow.add(block) && fork.check(block.slot(), block.body()));

      assertEquals(before, now);
      assertEquals(shownBefore.size(), shownNow.size());
      for (int i = 0; i < shownNow.size(); i++) {
        assertSame(shownBefore.get(i), shownNow.get(i), "the same block object, not a rebuilt one");
      }
    }
    var valid =
        MultiPeerBranchLedgerGate.configure(
                validator(),
                MultiPeerBranchLedgerGate.Mode.ENFORCE,
                false,
                new AnchoredBranchLedger(conwaySink, validator(), null, null)
                    .withClosures(untouchable))
            .validate(b1.point(), false, List.of(good.forkBlock(), goodNext.forkBlock()));
    assertEquals(VALID, valid.decision(), valid.toString());
  }

  /**
   * A node whose adoption folds no closure (no Leios wire, so no {@link BranchClosures}) keeps
   * judging ranking blocks alone, which is what it then applies: the output of the closure does not
   * exist on that node.
   */
  @Test
  void aNodeThatFoldsNoClosuresJudgesRankingBlocksAloneAsItAppliesThem() {
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict =
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, null)
            .validate(a1.point(), false, List.of(c2.forkBlock(), c3.forkBlock(), c4.forkBlock()));

    assertEquals(INVALID, verdict.decision(), verdict.toString());
  }

  // ── Hold the switch: a closure that is not held ─────────────────────────────────────────────

  /**
   * Owner ruling of 2026-10-13. Not held: the branch is not judged (no block reaches the judge), a
   * fetch of exactly that Endorser Block is started, ENFORCE does not adopt and MONITOR, which
   * never refuses, counts it. Held afterwards: the same branch is judged.
   */
  @Test
  void aBranchWhoseCertifiedClosureIsNotHeldIsNotJudgedUntilItIs() {
    held.set(null);
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
    List<BlockValidator.BranchBlock> blocks = branchBlocks(c2, c3, c4);
    BlockValidator v = validator();
    AnchoredBranchLedger ledger =
        new AnchoredBranchLedger(sink, v, null, null).withClosures(closures());
    List<BlockValidator.BranchBlock> shown = new ArrayList<>();

    AnchoredBranchLedger.Outcome outcome =
        ledger.judge(
            a1.point(),
            blocks,
            v.epochOfSlot(),
            (fork, block) -> shown.add(block) && fork.check(block.slot(), block.body()));

    assertEquals(AnchoredBranchLedger.Outcome.CLOSURE_NOT_HELD, outcome);
    assertTrue(shown.isEmpty(), "a branch that cannot be judged in full is not judged in part");
    assertEquals(
        List.of(ANNOUNCE_SLOT + ":" + java.util.HexFormat.of().formatHex(EB)),
        fetched,
        "one fetch, of the Endorser Block the branch certifies");

    MultiPeerBranchLedgerGate enforcing = gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures());
    var refused =
        enforcing.validate(
            a1.point(), false, List.of(c2.forkBlock(), c3.forkBlock(), c4.forkBlock()));
    assertEquals(UNAVAILABLE, refused.decision(), refused.toString());
    assertTrue(refused.refuse(), "ENFORCE holds the switch");
    assertEquals(1, enforcing.closureHeldBackBranches());
    assertEquals(0, enforcing.divergentBranches(), "not judged is not divergent");
    var monitored =
        gate(MultiPeerBranchLedgerGate.Mode.MONITOR, closures())
            .validate(a1.point(), false, List.of(c2.forkBlock(), c3.forkBlock(), c4.forkBlock()));
    assertEquals(UNAVAILABLE, monitored.decision());
    assertFalse(monitored.refuse(), "MONITOR never refuses");

    held.set(closure); // the fetch landed
    var judged =
        enforcing.validate(
            a1.point(), false, List.of(c2.forkBlock(), c3.forkBlock(), c4.forkBlock()));
    assertEquals(
        VALID, judged.decision(), "the same branch, judged at the next attempt: " + judged);
    assertFalse(judged.refuse());
  }

  /**
   * {@code Forker.hs:612-617}: a certifying block whose parent announced nothing certifies nothing
   * and is invalid upstream. bean cannot name the Endorser Block, so it cannot judge the branch in
   * full, and says so instead of judging the block's own body alone.
   */
  @Test
  void aCertifyingBlockWhoseParentAnnouncesNothingIsNotJudged() {
    Built plain = leios(3, 310, a1.hash(), null, false);
    Built certifier = leios(4, 340, plain.hash(), null, true);

    var verdict = enforce(plain, certifier);

    assertEquals(UNAVAILABLE, verdict.decision(), verdict.toString());
    assertTrue(verdict.refuse());
    assertTrue(fetched.isEmpty(), "there is no Endorser Block to name in a fetch");
  }

  /**
   * The first block of a branch certifies what the common ancestor announced: the announcement is
   * read from the ancestor's header on our chain.
   */
  @Test
  void theFirstBlockOfABranchCertifiesWhatTheCommonAncestorAnnounced() {
    anchorAnnounces.set(new EbFoldingBlockSink.Announced(ANNOUNCE_SLOT, EB));
    Built certifier = leios(3, 340, a1.hash(), null, true);
    Built next = leios(4, 360, certifier.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict = enforce(certifier, next);

    assertEquals(VALID, verdict.decision(), verdict.toString());
  }

  /**
   * CIP-0164 work reuse, as {@link EbFoldingBlockSink} applies it: a reference the chain up to the
   * common ancestor already applied is not applied again. Its inputs are gone, so judging it would
   * refuse a branch the adopting fold applies cleanly.
   */
  @Test
  void aReferenceTheAncestorsChainAlreadyAppliedIsNotJudgedOrFoldedAgain() {
    byte[] alreadyApplied = standalone(spend(filled(32, 0x7B), 0, -1, 1_000));
    LeiosEbReuseSet atAnchor = new LeiosEbReuseSet();
    atAnchor.markFolded(150, List.of(Blake2b.hash256(alreadyApplied)));
    reuseAtAnchor.set(atAnchor);
    held.set(List.of(alreadyApplied, standalone(closureBody)));
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict = enforce(c2, c3, c4);

    assertEquals(VALID, verdict.decision(), verdict.toString());
  }

  /**
   * {@code LeiosVoting.hs:475-477}: a closure transaction is validated at the Endorser Block's
   * slot, which is its announcer's. One whose validity interval ends between the announcement and
   * the certificate is valid; one that had ended before the announcement is not.
   */
  @Test
  void aClosureTransactionIsJudgedAtTheAnnounceSlot() {
    held.set(List.of(standalone(spend(SETTLED, 0, 320, 1_000))));
    assertEquals(VALID, enforce(c2, c3).decision(), "ttl 320 is after the announce slot 310");

    held.set(List.of(standalone(spend(SETTLED, 0, 305, 1_000))));
    assertEquals(INVALID, enforce(c2, c3).decision(), "ttl 305 had passed at the announce slot");
  }

  /**
   * ZD9, end to end: a raw-parts Dijkstra hierarchy (key 23, kept undecoded by the Conway decoder)
   * is judged and FOLDED through the gate on a fork. Block c2 carries a hierarchy whose SUB level
   * spends {@code A} into a new output; c3 spends that sub-level output. The branch is valid only
   * if the hierarchy's levels reach the candidate state. (-) the same c3 against a hierarchy-free
   * c2 finds no input.
   */
  @Test
  void aRawPartsHierarchyIsJudgedAndFoldedThroughTheGate() {
    com.zw3rk.bean.ledger.conway.TxLevelProjection.resetForTesting();
    com.zw3rk.bean.ledger.conway.TxLevelProjection.arm(
        com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels.INSTANCE);
    try {
      byte[] inputA = filled(32, 0xA8);
      byte[] inputB = filled(32, 0xB8);
      settled.put(inputA, 0, keyTxOut(2_000_000), 0);
      settled.put(inputB, 0, keyTxOut(2_000_000), 0);
      byte[] address = new byte[29];
      address[0] = 0x60;
      System.arraycopy(KEY_HASH, 0, address, 1, 28);
      byte[] sub = DijkstraSubTxWire.subTransactionBody(inputA, 0, address, 2_000_000);
      byte[] subTx = DijkstraSubTxWire.tx3(sub, witnesses(sub));
      byte[] parent =
          DijkstraSubTxWire.bodyWithSubTransactions(
              inputB, 0, address, 1_800_000, 200_000, List.of(subTx));
      byte[] hierarchyTx = DijkstraSubTxWire.tx3(parent, witnesses(parent));
      byte[] subId = Blake2b.hash256(sub);

      Built hier = leiosRaw(3, 310, a1.hash(), hierarchyTx);
      Built spendsSubOutput = leios(4, 340, hier.hash(), null, false, spend(subId, 0, -1, 2_000_000));
      var ok = enforce(hier, spendsSubOutput);
      assertEquals(VALID, ok.decision(), "the sub-level output is in the candidate state: " + ok);
      assertFalse(ok.refuse());

      // (-) without the hierarchy the sub output does not exist: the spend is refused.
      Built plain = leios(3, 310, a1.hash(), null, false);
      Built spendsMissing = leios(4, 340, plain.hash(), null, false, spend(subId, 0, -1, 2_000_000));
      var bad = enforce(plain, spendsMissing);
      assertEquals(INVALID, bad.decision(), "no such output: " + bad);
      assertTrue(bad.refuse());
    } finally {
      com.zw3rk.bean.ledger.conway.TxLevelProjection.resetForTesting();
    }
  }

  /** First slot of preview epoch 1: the certifying block lies past the anchor's epoch. */
  private static final long EPOCH1_SLOT = 86_400L * 5 + 7;

  private MultiPeerBranchLedgerGate cutGate(MultiPeerBranchLedgerGate.Mode mode) {
    BlockValidator v = validator();
    return MultiPeerBranchLedgerGate.configure(
        v,
        mode,
        false,
        new AnchoredBranchLedger(sink, v, null, null)
            .withClosures(closures())
            .withBoundaryCut());
  }

  /**
   * ZD8: an Endorser Block announced in epoch E and certified in epoch E+1. The adopting fold
   * applies its closure on the parent's state BEFORE the certifying block's fold crosses the
   * boundary ({@code Forker.hs:596-664}), so the closure leg belongs to the announce slot's epoch
   * and is judged on the anchor's state; only the certifying block, past the boundary, is cut.
   * (The TODO suggested cutting the closure leg by the certifying block's epoch: that would leave
   * the closure unjudged for no reason.)
   */
  @Test
  void aClosureAnnouncedBeforeTheBoundaryIsJudgedAndOnlyTheCertifyingBlockIsCut() {
    Built certifier = leios(4, EPOCH1_SLOT, c2.hash(), null, true);

    // (+) a sound closure: the branch is clean, the certifying block alone is boundary-unjudged,
    // so ENFORCE holds the branch until the certifying block can also be judged.
    MultiPeerBranchLedgerGate good = cutGate(MultiPeerBranchLedgerGate.Mode.ENFORCE);
    var ok = good.validate(a1.point(), false, List.of(c2.forkBlock(), certifier.forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
        ok.decision(),
        ok.toString());
    assertTrue(ok.refuse());
    assertEquals(1, good.boundaryUnjudged(), "only the certifying block lies past the boundary");
    assertEquals(0, good.validatedBranches());
    assertEquals(0, good.validatedPartialBranches());

    // (-) a closure whose input does not exist is found although its certifier is cut.
    held.set(List.of(standalone(spend(filled(32, 0x7A), 0, -1, 1_000))));
    var bad =
        cutGate(MultiPeerBranchLedgerGate.Mode.ENFORCE)
            .validate(a1.point(), false, List.of(c2.forkBlock(), certifier.forkBlock()));
    assertEquals(INVALID, bad.decision(), "the closure leg is judged before the cut: " + bad);
    assertTrue(bad.refuse());
  }

  // ── The production wiring ───────────────────────────────────────────────────────────────────

  /**
   * {@link BranchClosures#of} is what the boot stages hand the judge. It is present exactly when
   * the node's UTxO fold is an {@link EbFoldingBlockSink}, and then reads that fold's closure store
   * and reuse set: a branch is judged with its closure. Without the Leios fold it is null and the
   * judge is the one a non-Leios node always had.
   */
  @Test
  void theBootWiringGivesTheJudgeClosuresExactlyWhereAdoptionFoldsThem() {
    EbFoldingBlockSink.ClosureResolver store =
        (slot, ebHash) ->
            slot == ANNOUNCE_SLOT && Arrays.equals(ebHash, EB)
                ? Optional.of(closure)
                : Optional.empty();
    BranchClosures wired = BranchClosures.of(foldSinks(new EbFoldingBlockSink(sink, store), store));
    Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));

    var verdict =
        gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, wired)
            .validate(a1.point(), false, List.of(c2.forkBlock(), c3.forkBlock(), c4.forkBlock()));

    assertEquals(VALID, verdict.decision(), verdict.toString());
    assertNull(BranchClosures.of(foldSinks(sink, store)), "no Leios fold, no closures to judge");
  }

  private static FoldSinkStage.FoldSinks foldSinks(
      BlockSink utxoFold, EbFoldingBlockSink.ClosureResolver store) {
    return new FoldSinkStage.FoldSinks(
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        store,
        null,
        null,
        utxoFold,
        null,
        null,
        hash -> Optional.empty(),
        null,
        null);
  }

  // ── The single-peer window ──────────────────────────────────────────────────────────────────

  /**
   * The single-peer fork reorg holds the switch too: a preferred branch whose closure is not held
   * stays buffered and the chain untouched; when the closure is held, the next offer of the branch
   * has it judged and adopted. A single peer serves each block once, so dropping the branch would
   * leave nothing to judge. Our chain is one block longer here, so the branch is first preferred
   * when it holds the certifying block.
   */
  @Test
  void theSinglePeerReorgKeepsABranchUntilItsClosureIsHeld(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      Built own3 = leios(4, 320, own2.hash(), null, false);
      sink.applyBlock(own3.point(), own3.raw());
      for (Built b : List.of(a0, a1, own2, own3)) {
        db.addBlock(b.stored());
        monitor.check(b.header());
      }
      held.set(null);
      Built c4 = leios(5, 360, c3.hash(), null, false, spend(closureOutput(), 0, -1, 1_000));
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(monitor, sink, validator(), null, null, closures()));

      assertEquals(SinglePeerForkReorg.Result.BUFFERED, reorg.offer(c2.forkBlock(), c2.header()));
      assertEquals(
          SinglePeerForkReorg.Result.HELD_FOR_CLOSURE, reorg.offer(c3.forkBlock(), c3.header()));
      assertArrayEquals(own3.hash(), db.tip().orElseThrow().hash(), "the chain is untouched");
      assertEquals(own3.point(), sink.appliedPoint().orElseThrow(), "the sink is untouched");
      assertEquals(2, reorg.bufferedBlockCount(), "the branch is kept for the next attempt");
      assertFalse(fetched.isEmpty(), "a fetch of the closure was started");

      held.set(closure); // the fetch landed
      assertEquals(SinglePeerForkReorg.Result.SWITCHED, reorg.offer(c4.forkBlock(), c4.header()));
      assertArrayEquals(c4.hash(), db.tip().orElseThrow().hash());
    }
  }

  // ── Fixture ─────────────────────────────────────────────────────────────────────────────────

  private static List<BlockValidator.BranchBlock> branchBlocks(Built... branch) {
    return Arrays.stream(branch)
        .map(
            b -> {
              BlockView view = BlockView.decode(b.raw());
              return new BlockValidator.BranchBlock(
                  b.point().slot(),
                  b.hash(),
                  ConwayShapedBody.of(view),
                  BranchClosures.linkOf(view));
            })
        .toList();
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
                .map(Regression_p10_branch_judge_folds_certified_closures::standalone)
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

  /** A Dijkstra ranking block carrying already-encoded transactions (a raw-parts hierarchy). */
  private static Built leiosRaw(long blockNo, long slot, byte[] prevHash, byte[]... transactions) {
    SyntheticLeiosBlocks.Built block =
        SyntheticLeiosBlocks.v2Block(
            blockNo, slot, prevHash, null, false, null, Arrays.asList(transactions));
    BlockView view = BlockView.decode(block.block());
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

  private static HeaderMonitor acceptingMonitor() {
    PraosNonces initial =
        new PraosNonces(
            new Nonce(filled(32, 0x11)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    return new HeaderMonitor(
        initial,
        0,
        EpochSchedule.forNetwork("preview"),
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(8),
        HeaderMonitor.SLOTS_PER_KES_PERIOD,
        HeaderMonitor.MAX_KES_EVOLUTIONS,
        (raw, nonce, sigma, f, kesPeriod, maxKes, leadership, vrfHash) -> true);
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
