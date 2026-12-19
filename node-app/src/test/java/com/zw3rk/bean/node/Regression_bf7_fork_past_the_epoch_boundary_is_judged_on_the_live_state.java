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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BF7 (Leios magic 164, 2026-12-19): a fork whose common ancestor lies before an epoch boundary and
 * whose blocks lie after it was held by the enforcing multi-peer gate for ever ({@code
 * multipeer_gate_boundary_unjudged}: the anchored judge does not run the epoch transition on a
 * candidate), however long the fork grew. The producer had forged the first block of the new epoch
 * on the same parent the network built on; its tip froze while the network advanced.
 *
 * <p>Shape here (epoch = slot / 100): ancestor A at slot 10 (epoch 0); our own chain O1 at 105 and
 * O2 at 130 (epoch 1); the network's fork F1 at 110, F2 at 140, F3 at 150 (epoch 1), strictly
 * longer. Driven through the real executor, coordinator, chain store, UTxO sink and gate.
 *
 * <p>The fix judges such a fork block by block on the live state at each block's parent, after the
 * switch has rolled the derived state back to the ancestor: the state the forward path judges the
 * first block of a new epoch against (it runs the epoch transition). A block is linked into the
 * chain store only after it was judged, a valid fork is adopted, and an invalid block stops the
 * switch and puts our own chain back.
 */
final class Regression_bf7_fork_past_the_epoch_boundary_is_judged_on_the_live_state {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private static final HexFormat HEX = HexFormat.of();

  /** The key that owns {@link #COIN_TX}#0, and its enterprise (testnet) address. */
  private static final byte[] PAYMENT_SECRET =
      SyntheticConwayChain.filled(Ed25519.SECRET_KEY_SIZE, 5);

  private static final byte[] PAYMENT_VKEY = Ed25519.derivePublicKey(PAYMENT_SECRET);
  private static final byte[] ADDRESS = concat(new byte[] {0x60}, Blake2b.hash224(PAYMENT_VKEY));

  /** The transaction id of the one coin a fork block may spend (see {@link #coinExistsAt}). */
  private static final byte[] COIN_TX = SyntheticConwayChain.filled(32, 0x33);

  @TempDir Path dir;

  private ChainDb db;
  private MultiForkUtxoSink sink;
  private ChainDbReorgExecutor executor;
  private MultiPeerBranchLedgerGate gate;

  /** Every block the chain store linked, in order (the adoption seam). */
  private final List<String> linked = new CopyOnWriteArrayList<>();

  /** What the switch did to the derived state, in order: begin, end, rollback@slot, apply@slot. */
  private final List<String> sinkCalls = new CopyOnWriteArrayList<>();

  private BlockValidator validator;

  private final Map<String, ReorgCoordinator.ForkBlock> bodies = new HashMap<>();

  private ReorgCoordinator.ForkBlock ancestor;
  private ReorgCoordinator.ForkBlock own1;
  private ReorgCoordinator.ForkBlock own2;

  /**
   * Where the coin {@link #COIN_TX}#0 exists: the live view the validator reads answers it only
   * while the derived state stands at a point this accepts. Nowhere by default.
   */
  private volatile Predicate<LedgerPoint> coinExistsAt = point -> false;

  @BeforeEach
  void setUp() {
    db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 10);
    sink =
        new MultiForkUtxoSink(
            new MultiForkUtxo(new EmptySettled(), "main"), "main", null, null, 8, 8);
    ancestor = block(0, 10, new byte[0], false);
    own1 = block(1, 105, ancestor.point().hash(), false);
    own2 = block(2, 130, own1.point().hash(), false);
    for (ReorgCoordinator.ForkBlock b : List.of(ancestor, own1, own2)) {
      assertTrue(db.addBlock(b.stored()));
      sink.applyBlock(b.point(), b.rawBlock());
    }
    db.adoptionObserver((blockNo, slot, hash) -> linked.add(HEX.formatHex(hash)));

    validator = new BlockValidator(new LiveView(), new ProtocolParams(0, 0), 0);
    validator.setEpochOfSlot(slot -> slot / 100);
    gate =
        MultiPeerBranchLedgerGate.configure(
            validator,
            MultiPeerBranchLedgerGate.Mode.ENFORCE,
            false,
            new AnchoredBranchLedger(sink, validator, null, null).withBoundaryCut());
    executor =
        new ChainDbReorgExecutor(
            db,
            new ReorgCoordinator(db, new RecordingSink()),
            headers -> {
              List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
              for (BlockHeader h : headers) {
                out.add(bodies.get(HEX.formatHex(h.headerHash())));
              }
              return Optional.of(out);
            },
            false,
            512,
            8L * 1024 * 1024);
    executor.setBranchLedgerValidator(gate);
  }

  @AfterEach
  void tearDown() {
    db.close();
  }

  /** The incident: a valid, strictly longer fork entirely past the boundary is adopted. */
  @Test
  void validForkPastTheBoundaryFromAPreBoundaryAncestorIsAdopted() {
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), report.toString());
    assertNull(report.rejected());
    assertTip(f3);
    assertEquals(
        List.of(hex(f1), hex(f2), hex(f3)), linked, "each fork block linked once, in order");
    assertTrue(db.get(own1.point().hash()).isEmpty(), "our own displaced block is gone");
  }

  /** A fork that judges a pre-boundary leg on the anchor first, then crosses: adopted too. */
  @Test
  void validForkWithAPreBoundaryLegThenTheBoundaryIsAdopted() {
    var f1 = block(1, 50, ancestor.point().hash(), false);
    var f2 = block(2, 115, f1.point().hash(), false);
    var f3 = block(3, 160, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), report.toString());
    assertTip(f3);
  }

  /** The first block past the boundary is invalid: refused before linking, our chain kept. */
  @Test
  void invalidFirstBlockPastTheBoundaryIsRefusedAndOurChainIsKept() {
    var f1 = block(1, 110, ancestor.point().hash(), true);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.REJECTED_INVALID, report.outcome(), report.toString());
    assertNotNull(report.rejected());
    assertEquals(0, report.rejected().index());
    assertArrayEquals(f1.point().hash(), report.rejected().point().hash());
    assertTip(own2);
    assertFalse(linked.contains(hex(f1)), "the invalid block never reached the chain store");
    assertFalse(linked.contains(hex(f2)));
    assertFalse(linked.contains(hex(f3)));
    assertTrue(gate.divergentBranches() >= 1);
  }

  /** A later block is invalid: the switch stops there and our (longer) chain is put back. */
  @Test
  void invalidLaterBlockIsRefusedAndOurChainIsPutBack() {
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), true);
    var f3 = block(3, 150, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.REJECTED_INVALID, report.outcome(), report.toString());
    assertEquals(1, report.rejected().index());
    assertArrayEquals(f2.point().hash(), report.rejected().point().hash());
    assertTip(own2);
    assertTrue(linked.contains(hex(f1)), "the judged valid block was linked");
    assertFalse(linked.contains(hex(f2)), "the invalid block never reached the chain store");
    assertFalse(linked.contains(hex(f3)), "nothing after it was linked");
  }

  /**
   * Discriminating: the coin exists only in the state at OUR tip, not at the ancestor. A judge that
   * read the live state before rolling it back would pass the fork; judged at its parent the spend
   * has no input, so it is refused and our chain is kept.
   */
  @Test
  void aForkBlockIsJudgedOnTheStateAtItsParentNotOnOurTip() {
    coinExistsAt = point -> point.equals(own2.point());
    var f1 = block(1, 110, ancestor.point().hash(), List.of(spendCoin()));
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.REJECTED_INVALID, report.outcome(), report.toString());
    assertEquals(0, report.rejected().index());
    assertTip(own2);
    for (var forkBlock : List.of(f1, f2, f3)) {
      assertFalse(linked.contains(hex(forkBlock)), "nothing of the fork reached the chain store");
    }
  }

  /** The converse: the coin exists only at the ancestor, so the spend at its parent is valid. */
  @Test
  void aSpendValidOnlyAtTheAncestorIsAdopted() {
    coinExistsAt = point -> point.equals(ancestor.point());
    var f1 = block(1, 110, ancestor.point().hash(), List.of(spendCoin()));
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), report.toString());
    assertTip(f3);
  }

  /**
   * A block the live judge cannot judge (no verdict, not a finding) stops the switch as a hold: our
   * chain is put back, nothing names the block as refused, and the fork is retried later.
   */
  @Test
  void aBlockTheLiveJudgeCannotJudgeHoldsTheForkAndKeepsOurChain() {
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);
    executor.setBranchLedgerValidator(holdingAt(f2));

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, report.outcome(), report.toString());
    assertNull(report.rejected(), "a hold names no block as refused");
    assertTip(own2);
    assertFalse(linked.contains(hex(f2)));
    assertFalse(linked.contains(hex(f3)));
  }

  /**
   * Fable review finding 1: the forge's exact-tip readiness must stay withdrawn while the store
   * stands at the bare ancestor. The reorg batch opens before the derived state rolls back (an
   * out-of-batch rollback re-arms readiness at the rollback point, which is the store tip here).
   */
  @Test
  void theReorgBatchOpensBeforeTheDerivedStateRollsBack() {
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), report.toString());
    assertEquals(
        List.of("begin", "rollback@10", "apply@110", "apply@140", "apply@150", "end"), sinkCalls);
  }

  /**
   * Something appends onto the bare ancestor during the switch (readiness is withdrawn, so a forge
   * cannot; this is the defence behind it): the fork's block is not linked onto the moved tip, the
   * attempt is benign (KEPT, no block named as refused, the peer is not dropped) and our chain is
   * put back.
   */
  @Test
  void aTipThatMovesDuringTheSwitchIsARaceNotARefusal() {
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);
    var intruder = block(1, 111, ancestor.point().hash(), false);
    executor.setBranchLedgerValidator(
        new DelegatingGate() {
          @Override
          public Verdict validate(
              LedgerPoint at, boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
            Verdict verdict = gate.validate(at, forwardExtend, branch);
            if (forwardExtend && branch.equals(List.of(f1))) {
              assertTrue(db.addBlock(intruder.stored()), "the intruder lands on the ancestor");
            }
            return verdict;
          }
        });

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.KEPT, report.outcome(), report.toString());
    assertNull(report.rejected(), "a race names no block as refused");
    assertTip(own2);
    assertFalse(linked.contains(hex(f1)), "nothing was linked onto the moved tip");
  }

  /**
   * Fable review finding 2: a fork the live judge held is not rolled back and restored again on
   * every round. Within the backoff the plain hold answers; after it the judged switch retries.
   */
  @Test
  void aLiveJudgeHoldBacksOffBeforeTheNextJudgedSwitch() {
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);
    executor.setBranchLedgerValidator(holdingAt(f2));

    var first = execute(f1, f2, f3);
    assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, first.outcome(), first.toString());
    int switchesAfterFirst = rollbacks();
    assertEquals(2, switchesAfterFirst, "one judged switch, then the restore of our chain");

    var second = execute(f1, f2, f3);
    assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, second.outcome(), second.toString());
    assertEquals(switchesAfterFirst, rollbacks(), "backing off: our chain was not touched");
    assertTip(own2);

    executor.setLiveJudgeHoldBackoffNanos(0);
    var third = execute(f1, f2, f3);
    assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, third.outcome(), third.toString());
    assertEquals(
        switchesAfterFirst + 2, rollbacks(), "after the backoff the judged switch retries");
    assertTip(own2);
  }

  /**
   * Fable review finding 3: the first block of the new epoch is judged by the forward judge on the
   * live state at its parent, so the epoch transition is asked of the ledger exactly there: once,
   * for that block's slot, while the derived state stands at the ancestor (epoch 0).
   */
  @Test
  void theEpochTransitionIsAskedForOnTheLiveStateAtTheAncestor() {
    List<String> ticks = new CopyOnWriteArrayList<>();
    validator.setTickedLedger(
        new TickedLedgerView.Source() {
          @Override
          public long currentEpoch() {
            return sink.appliedPoint().map(p -> p.slot() / 100).orElse(-1L);
          }

          @Override
          public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
            ticks.add(request.slot() + "@" + sink.appliedPoint().orElseThrow().slot());
            return Optional.empty(); // no view: the judge abstains on what reads it
          }

          @Override
          public Set<String> poolsChangedAtBoundary(long epoch) {
            return Set.of();
          }
        });
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);

    var report = execute(f1, f2, f3);

    assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), report.toString());
    assertEquals(List.of("110@10"), ticks, "one transition, for F1, on the state at the ancestor");
  }

  /** The kill switch restores the old hold: the reproducer of the incident's frozen tip. */
  @Test
  void withTheLiveJudgeOffTheForkIsHeldForEver() {
    executor.setBoundaryForkLiveJudge(false);
    var f1 = block(1, 110, ancestor.point().hash(), false);
    var f2 = block(2, 140, f1.point().hash(), false);
    var f3 = block(3, 150, f2.point().hash(), false);

    for (int round = 1; round <= 3; round++) {
      var report = execute(f1, f2, f3);
      assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, report.outcome(), report.toString());
      assertTip(own2);
    }
    assertEquals(3, gate.unavailableBranches());
    assertTrue(linked.isEmpty());
  }

  /** The real gate, except that the live judge cannot judge {@code block} (no verdict). */
  private ChainDbReorgExecutor.BranchLedgerValidator holdingAt(ReorgCoordinator.ForkBlock block) {
    return new DelegatingGate() {
      @Override
      public Verdict validate(
          LedgerPoint at, boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
        if (forwardExtend && branch.equals(List.of(block))) {
          return new Verdict(Decision.STATE_UNAVAILABLE, true, "fixture: not judgeable");
        }
        return gate.validate(at, forwardExtend, branch);
      }
    };
  }

  /** A validator that answers as the real gate does; tests override the 3-argument form. */
  private abstract class DelegatingGate implements ChainDbReorgExecutor.BranchLedgerValidator {
    @Override
    public Verdict validate(boolean forwardExtend, List<ReorgCoordinator.ForkBlock> branch) {
      return validate(null, forwardExtend, branch);
    }
  }

  /** How many times a switch rolled the derived state back to the ancestor (judged or restore). */
  private int rollbacks() {
    String toAncestor = "rollback@" + ancestor.point().slot();
    return (int) sinkCalls.stream().filter(toAncestor::equals).count();
  }

  /** The UTxO sink, recording the order of what a switch asks of the derived state. */
  private final class RecordingSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      sinkCalls.add("apply@" + point.slot());
      sink.applyBlock(point, rawBlock);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      sinkCalls.add("rollback@" + point.slot());
      sink.rollbackTo(point);
    }

    @Override
    public void beginReorgBatch() {
      sinkCalls.add("begin");
    }

    @Override
    public void endReorgBatch() {
      sinkCalls.add("end");
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return sink.appliedPoint();
    }
  }

  private ChainDbReorgExecutor.ExecReport execute(ReorgCoordinator.ForkBlock... fork) {
    List<BlockHeader> headers = new ArrayList<>();
    for (ReorgCoordinator.ForkBlock b : fork) {
      headers.add(BlockView.decode(b.rawBlock()).header());
    }
    return executor.executeReport(ancestor.point().hash(), headers, () -> true);
  }

  private void assertTip(ReorgCoordinator.ForkBlock expected) {
    assertArrayEquals(expected.point().hash(), db.tip().orElseThrow().hash(), "chain store tip");
    assertEquals(expected.point(), sink.appliedPoint().orElseThrow(), "derived state tip");
  }

  private static String hex(ReorgCoordinator.ForkBlock b) {
    return HEX.formatHex(b.point().hash());
  }

  /** A synthetic Conway block; {@code missingInput} spends an input that does not exist. */
  private ReorgCoordinator.ForkBlock block(
      long number, long slot, byte[] parent, boolean missingInput) {
    return block(number, slot, parent, missingInput ? List.of(missingInputTx()) : List.of());
  }

  /** A transaction spending an input no state holds, unwitnessed. */
  private static Tx missingInputTx() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SyntheticConwayChain.filled(32, 0x7c))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new Tx(body, new CborWriter().writeMapHeader(0).toByteArray());
  }

  /** A signed transaction spending {@link #COIN_TX}#0 (1.2 ada) to 1 ada plus a 0.2 ada fee. */
  private static Tx spendCoin() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(COIN_TX)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(ADDRESS)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(200_000)
            .toByteArray();
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(PAYMENT_VKEY)
            .writeBytes(Ed25519.sign(PAYMENT_SECRET, Blake2b.hash256(body)))
            .toByteArray();
    return new Tx(body, witnesses);
  }

  /** A transaction: its body and its witness set, both encoded. */
  private record Tx(byte[] body, byte[] witnesses) {}

  /** A synthetic Conway block carrying {@code txs}. */
  private ReorgCoordinator.ForkBlock block(long number, long slot, byte[] parent, List<Tx> txs) {
    byte[] header = SyntheticConwayChain.header(number, slot, parent, (int) slot, ISSUER, 0);
    var writer =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(txs.size());
    for (Tx tx : txs) {
      writer.writeEncoded(tx.body());
    }
    writer.writeArrayHeader(txs.size());
    for (Tx tx : txs) {
      writer.writeEncoded(tx.witnesses());
    }
    byte[] raw = writer.writeMapHeader(0).writeArrayHeader(0).toByteArray();
    byte[] hash = BlockView.decode(raw).header().headerHash();
    var stored =
        new ChainDb.Block(
            number,
            slot,
            hash,
            parent,
            SyntheticConwayChain.ns8Header(number, slot, parent, (int) slot, ISSUER, 0),
            raw);
    var fb = new ReorgCoordinator.ForkBlock(stored, new LedgerPoint(slot, hash), raw);
    bodies.put(HEX.formatHex(hash), fb);
    return fb;
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  /**
   * The validator's live UTxO view: the coin {@link #COIN_TX}#0 exists exactly while the derived
   * state stands where {@link #coinExistsAt} says. Lookup-only, as the production live view is
   * used.
   */
  private final class LiveView extends AbstractMap<Transaction.Input, UtxoEntry> {
    @Override
    public UtxoEntry get(Object key) {
      if (key instanceof Transaction.Input input
          && input.index() == 0
          && Arrays.equals(input.txId(), COIN_TX)
          && sink.appliedPoint().filter(coinExistsAt).isPresent()) {
        return ConwayTx.decodeTxOutEntry(
            new CborWriter()
                .writeArrayHeader(2)
                .writeBytes(ADDRESS)
                .writeUInt(1_200_000)
                .toByteArray());
      }
      return null;
    }

    @Override
    public boolean containsKey(Object key) {
      return get(key) != null;
    }

    @Override
    public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
      return Set.of();
    }
  }

  private static final class EmptySettled implements SettledStore {
    @Override
    public UtxoLookup lookup(byte[] txId, long index) {
      return UtxoLookup.ABSENT;
    }

    @Override
    public void put(byte[] txId, long index, byte[] value, long slot) {}

    @Override
    public void delete(byte[] txId, long index, long slot) {}

    @Override
    public UtxoRun flush(long slot) {
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return Long.MIN_VALUE;
    }
  }
}
