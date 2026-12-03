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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * wbheld: the ledger gate held an in-window 1-block fork forever, reporting the ancestor state
 * "not retained", on a chain that had just crossed an epoch boundary.
 *
 * <p>The shape is workbench plutus-secp-ecdsa attempt-2 (Bean cut 31d690338, 6 producers, k=3,
 * epoch length 600, Conway-born genesis): 22 forward extensions adopted — including across the
 * slot-600 boundary — then the first fork at block 24→25 is held with {@code
 * outcome=HELD_UNJUDGED rollbackDepth=1 vs k=3} while the tip (block 25, slot 638) and its
 * ancestor (block 24, slot 618) sit one block deep in the window.
 *
 * <p>The fixture below rebuilds that shape with production wiring: the real UTxO sink, the real
 * σ tracker with this network's k as its undo depth, the real governance tracker, a short-epoch
 * schedule on every seam, forward extensions across the boundary, and a 1-block fork whose
 * ancestor is one below the tip just past the boundary. The fork double-spends our tip's output,
 * so it is VALID at the ancestor and INVALID at the live tip: a gate that judged the live tip
 * could not pass (pinned by {@link #sameForkJudgedAtLiveTipIsInvalid}).
 *
 * <p>Characterization, not the bug's reproduction: these tests pass on the current cut, proving
 * the lockstep retention path retains every in-window ancestor lookup. The attempt-2 trigger
 * itself (a transient the harvested data cannot reconstruct) is not modeled here; what is
 * locked is the property the fix guarantees — retained/rebuildable ancestor state for every
 * in-window ancestor — plus the diagnostic that names the exact lookup when it ever fails
 * again.
 */
final class Regression_wbheld_gate_ancestor_retention {

  /** The workbench k: the σ undo log covers exactly this many blocks. */
  private static final int K = 3;

  /** Short epochs, like the workbench genesis (600 slots) at unit-test scale. */
  private static final long EPOCH_LENGTH = 20;

  private static final EpochSchedule SCHEDULE = EpochSchedule.fromGenesis(EPOCH_LENGTH);

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** A key-locked output in the settled base, i.e. at every ancestor below. */
  private static final byte[] SETTLED_ID = SyntheticConwayChain.filled(32, 0x6A);

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, K, 500);
  private final LedgerStateTracker sigma =
      new LedgerStateTracker(new LedgerState(), SCHEDULE, 20, EPOCH_LENGTH, 0, K);
  private final GovernanceTracker gov =
      new GovernanceTracker(
          GovState.EMPTY, VoteDelegationState.EMPTY, SCHEDULE::epochOf, () -> 10L);

  private BlockValidator validator() {
    return validator(new HashMap<>());
  }

  private BlockValidator validator(Map<Transaction.Input, UtxoEntry> liveView) {
    BlockValidator v = new BlockValidator(liveView, new ProtocolParams(0, 0), 0);
    v.setEpochOfSlot(SCHEDULE::epochOf);
    return v;
  }

  private AnchoredBranchLedger ancestors(BlockValidator v) {
    return new AnchoredBranchLedger(sink, v, sigma, gov).withBoundaryCut();
  }

  private MultiPeerBranchLedgerGate gate(BlockValidator v) {
    return MultiPeerBranchLedgerGate.configure(
        v, MultiPeerBranchLedgerGate.Mode.ENFORCE, false, ancestors(v));
  }

  /** Folds the attempt-2 shape: forwards across the boundary, tip one block above the anchor. */
  private Chain foldChain() {
    settled.put(SETTLED_ID, 0, keyTxOut(1_000), 0);
    byte[] spendSettled = spendTx(SETTLED_ID, 0, keyTxOut(1_000));
    byte[] spendO1 = spendTx(ConwayTx.txId(spendSettled), 0, keyTxOut(1_000));
    byte[] spendO2 = spendTx(ConwayTx.txId(spendO1), 0, keyTxOut(1_000));
    BuiltBlock b0 = emptyBlock(0, 2, new byte[0], 1);
    BuiltBlock b1 = emptyBlock(1, 4, b0.hash(), 2);
    BuiltBlock b2 = signedBlock(2, 6, b1.hash(), 3, spendSettled);
    BuiltBlock b3 = emptyBlock(3, 8, b2.hash(), 4);
    // The epoch boundary (slot 20) falls between b3 and b4.
    BuiltBlock b4 = emptyBlock(4, 22, b3.hash(), 5);
    BuiltBlock b5 = signedBlock(5, 24, b4.hash(), 6, spendO1);
    BuiltBlock b6 = emptyBlock(6, 26, b5.hash(), 7);
    BuiltBlock b7 = signedBlock(7, 28, b6.hash(), 8, spendO2);
    for (BuiltBlock b : List.of(b0, b1, b2, b3, b4, b5, b6, b7)) {
      sink.applyBlock(b.point(), b.raw());
      sigma.applyBlock(b.point(), b.raw());
      gov.applyBlock(b.point(), b.raw());
    }
    // The fork: spends O2 like our tip does, but parented at b6 — valid at the ancestor,
    // a double-spend at the live tip.
    BuiltBlock fork =
        signedBlock(
            8, 29, b6.hash(), 9, spendTx(ConwayTx.txId(spendO1), 0, keyTxOut(1_000)));
    return new Chain(b6, b7, fork, spendO2);
  }

  /**
   * The folded chain plus the tip transaction's body bytes, so a test can seed a validator live
   * view with the tip's real live output.
   */
  private record Chain(BuiltBlock anchor, BuiltBlock tip, BuiltBlock fork, byte[] tipTx) {}

  private static BlockValidator.BranchBlock branchBlock(BuiltBlock b) {
    BlockView view = BlockView.decode(b.raw());
    return new BlockValidator.BranchBlock(
        b.point().slot(), ConwayShapedBody.of(view, false));
  }

  @Test
  void inWindowForkJustPastTheBoundaryIsJudgedValid() {
    Chain chain = foldChain();
    BlockValidator v = validator();

    var verdict = gate(v).validate(chain.anchor().point(), false, List.of(chain.fork().forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        verdict.decision(),
        "a 1-deep fork past the boundary must be judged, not held: " + verdict);
    assertFalse(verdict.refuse(), "ENFORCE adopts a valid in-window fork");
  }

  @Test
  void inWindowForkJustPastTheBoundaryRetainsEveryAncestorLookup() {
    Chain chain = foldChain();
    BlockValidator v = validator();
    AncestorDiag diag = new AncestorDiag();

    AnchoredBranchLedger.Outcome outcome =
        ancestors(v)
            .judge(
                chain.anchor().point(),
                List.of(branchBlock(chain.fork())),
                SCHEDULE::epochOf,
                (fork, block) -> true,
                null,
                diag);

    assertEquals(AnchoredBranchLedger.Outcome.VALID, outcome);
    assertNull(
        diag.failedStep(), "no ancestor lookup may fail one block deep: " + diag.render());
  }

  @Test
  void laggingDeciderHoldsForkInEnteredEpochAndNamesParams() {
    Chain chain = foldChain();
    BlockValidator v = validator();
    // Production from-genesis wiring (LedgerStage.followNetworkDecidedParameters): the validator
    // follows the decided-parameters source, whose monitor has not entered the new epoch and has
    // no decision for it — while the ledger tip already crossed the boundary.
    v.followDecidedParameters(
        () -> java.util.OptionalLong.of(0L), epoch -> java.util.Optional.empty());
    AncestorDiag diag = new AncestorDiag();

    AnchoredBranchLedger.Outcome outcome =
        ancestors(v)
            .judge(
                chain.anchor().point(),
                List.of(branchBlock(chain.fork())),
                SCHEDULE::epochOf,
                (fork, block) -> true,
                null,
                diag);

    assertEquals(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, outcome);
    assertTrue(
        diag.failedStep() != null
            && diag.failedStep().startsWith("params.protocolParamsForEpoch"),
        "the missing parameters are named: " + diag.render());
  }

  @Test
  void unknownAncestorStaysUnavailableAndNamesTheMissingLookup() {
    Chain chain = foldChain();
    BlockValidator v = validator();
    AncestorDiag diag = new AncestorDiag();
    LedgerPoint unknown =
        new LedgerPoint(
            chain.anchor().point().slot(), SyntheticConwayChain.filled(32, 0x7F));

    AnchoredBranchLedger.Outcome outcome =
        ancestors(v)
            .judge(
                unknown,
                List.of(branchBlock(chain.fork())),
                SCHEDULE::epochOf,
                (fork, block) -> true,
                null,
                diag);

    assertEquals(AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE, outcome);
    assertEquals(
        "utxo.handleAt", diag.failedStep(), "the first missing lookup is named: " + diag.render());
    assertTrue(diag.ranges().keySet().containsAll(List.of("branch", "utxo", "accounts", "gov")),
        "every wired store reports its retained range: " + diag.render());

    var verdict = gate(v).validate(unknown, false, List.of(chain.fork().forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE, verdict.decision());
    assertTrue(verdict.refuse(), "never judged against a guessed state");
  }

  /**
   * The fork is a double-spend at the live tip (it spends the output our tip already spent), so
   * judging it as a forward extension must be INVALID and refused — while a block spending the
   * tip's actually-live output is VALID. The pair proves the ancestor-VALID verdict above comes
   * from judging the ancestor state, not from a gate that rubber-stamps.
   */
  @Test
  void sameForkJudgedAtLiveTipIsInvalid() {
    Chain chain = foldChain();
    // The tip's real live UTxO: only O3 (the output of the tip's own transaction) is unspent.
    Map<Transaction.Input, UtxoEntry> liveView =
        Map.of(
            new Transaction.Input(ConwayTx.txId(chain.tipTx()), 0),
            new UtxoEntry(1_000, Credential.keyHash(KEY_HASH), MultiAsset.EMPTY));
    BlockValidator v = validator(liveView);

    var verdict =
        gate(v).validate(chain.tip().point(), true, List.of(chain.fork().forkBlock()));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "the same fork judged at the live tip must be a refused double-spend: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE refuses the live-tip double-spend");

    // Positive control: spending the actually-live O3 at the tip is fine.
    BuiltBlock next =
        signedBlock(
            9, 30, chain.tip().hash(), 10, spendTx(ConwayTx.txId(chain.tipTx()), 0, keyTxOut(1_000)));
    var good = gate(v).validate(chain.tip().point(), true, List.of(next.forkBlock()));
    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        good.decision(),
        "spending the live output at the tip must validate: " + good);
    assertFalse(good.refuse(), "ENFORCE adopts the valid extension");
  }

  /**
   * Arming the diagnostic must not change what the gate decides: the same fork, judged with the
   * flag off and on, yields the identical verdict (decision, detail, refuse) — both for the
   * VALID ancestor judgement and for a HELD one.
   */
  @Test
  void armedAndUnarmedVerdictsAreIdentical() {
    Chain chain = foldChain();
    String saved = System.getProperty(AncestorDiag.PROPERTY);
    try {
      System.clearProperty(AncestorDiag.PROPERTY);
      var validOff =
          gate(validator())
              .validate(chain.anchor().point(), false, List.of(chain.fork().forkBlock()));
      BlockValidator lagging = validator();
      lagging.followDecidedParameters(
          () -> java.util.OptionalLong.of(0L), epoch -> java.util.Optional.empty());
      var heldOff =
          gate(lagging).validate(chain.anchor().point(), false, List.of(chain.fork().forkBlock()));

      System.setProperty(AncestorDiag.PROPERTY, "true");
      var validOn =
          gate(validator())
              .validate(chain.anchor().point(), false, List.of(chain.fork().forkBlock()));
      BlockValidator laggingOn = validator();
      laggingOn.followDecidedParameters(
          () -> java.util.OptionalLong.of(0L), epoch -> java.util.Optional.empty());
      var heldOn =
          gate(laggingOn)
              .validate(chain.anchor().point(), false, List.of(chain.fork().forkBlock()));

      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID, validOff.decision());
      assertEquals(validOff.decision(), validOn.decision());
      assertEquals(validOff.detail(), validOn.detail());
      assertEquals(validOff.refuse(), validOn.refuse());
      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.STATE_UNAVAILABLE,
          heldOff.decision());
      assertEquals(heldOff.decision(), heldOn.decision());
      assertEquals(heldOff.detail(), heldOn.detail());
      assertEquals(heldOff.refuse(), heldOn.refuse());
    } finally {
      if (saved == null) {
        System.clearProperty(AncestorDiag.PROPERTY);
      } else {
        System.setProperty(AncestorDiag.PROPERTY, saved);
      }
    }
  }

  @Test
  void ancestorDiagIsOffByDefault() {
    String saved = System.getProperty(AncestorDiag.PROPERTY);
    try {
      System.clearProperty(AncestorDiag.PROPERTY);
      assertFalse(AncestorDiag.enabled(), "the diagnostic must be default-off");
    } finally {
      if (saved == null) {
        System.clearProperty(AncestorDiag.PROPERTY);
      } else {
        System.setProperty(AncestorDiag.PROPERTY, saved);
      }
    }
  }

  // ── Fixture helpers (mirrors Regression_la1_gate_reconstructs_ancestor_state) ─────────────────

  private static BuiltBlock emptyBlock(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0) // invalid_transactions
            .toByteArray();
    return built(raw);
  }

  /** A block carrying {@code txBody}, witnessed by the fixture key. */
  private static BuiltBlock signedBlock(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, ConwayTx.txId(txBody)))
            .toByteArray();
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(txBody)
            .writeArrayHeader(1)
            .writeEncoded(witnesses)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return built(raw);
  }

  private static byte[] spendTx(byte[] txId, long index, byte[] output) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** An output locked by the fixture key. */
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

  private static BuiltBlock built(byte[] rawBlock) {
    BlockHeader header = BlockView.decode(rawBlock).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    com.zw3rk.bean.storage.ChainDb.Block stored =
        new com.zw3rk.bean.storage.ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            storedHeader,
            rawBlock);
    LedgerPoint point = new LedgerPoint(header.slot(), header.headerHash());
    return new BuiltBlock(
        rawBlock, header, stored, point, new ReorgCoordinator.ForkBlock(stored, point, rawBlock));
  }

  private record BuiltBlock(
      byte[] raw,
      BlockHeader header,
      com.zw3rk.bean.storage.ChainDb.Block stored,
      LedgerPoint point,
      ReorgCoordinator.ForkBlock forkBlock) {
    byte[] hash() {
      return header.headerHash();
    }
  }

  private static final class MemorySettled implements SettledStore {
    private final Map<com.zw3rk.bean.storage.UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(
          new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new com.zw3rk.bean.storage.UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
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
