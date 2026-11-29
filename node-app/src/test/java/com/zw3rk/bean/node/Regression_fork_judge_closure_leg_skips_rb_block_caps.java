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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.leios.LeiosEbReuseSet;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The fork judge applied the ranking block's block-level caps to an Endorser Block closure: a
 * certifying ranking block whose closure resolved more than {@code maxRefScriptSizePerBlock}
 * reference-script bytes was refused with {@code BodyRefScriptsSizeTooBig}, while the Haskell node
 * adopted it (magic-164: {@code c0c61bbc} resolving 1 333 760 bytes and {@code 3ac09f8} resolving 1
 * 109 248 bytes against the 1 MiB cap; the Leios follow stalled 23.7 h).
 *
 * <p><b>The defect.</b> On the forward path the closure steps are judged with closure context
 * (the caps are skipped), but a fork below the tip is judged leg by leg through {@link
 * AnchoredBranchLedger}: a certifying block expands to a closure-only leg shown as {@code
 * BranchBlock(announceSlot, certifyingHash, closureBody)}, and the per-leg judge re-judged that
 * leg as a standalone ranking block — {@code BlockValidator#judgeBranchFromLiveTip(List.of(block))}
 * in the multi-peer gate, {@code BlockValidator#check} in the single-peer window — so the closure's
 * transactions were tallied against the ranking block's cap. Upstream's Dijkstra BBODY only ever
 * measures {@code txSeqBlockBodyL}, the ranking block's own transactions (cardano-ledger-leios
 * {@code 9df9f98c}, {@code Dijkstra/Rules/Bbody.hs:377-394}, via Conway's {@code
 * validateBodyRefScriptsSizeTooBig} over the governed {@code maxRefScriptSizePerBlock}; the same at
 * the w38 pin {@code d93c6546}), and no rule caps an Endorser Block's total.
 *
 * <p><b>The fix.</b> The expanded closure leg is marked ({@link
 * BlockValidator.BranchBlock#closureOnly}), and every re-judge honors the mark: the leg is judged
 * with closure context (the block-level caps and only those are skipped; every per-transaction
 * rule still runs), on the gate path and on the window path alike.
 *
 * <p>Fixture: {@code a0 <- a1 <- own2} is our chain; candidates fork at {@code a1}. {@code c2}
 * announces Endorser Block {@link #EB} at {@link #ANNOUNCE_SLOT}, {@code c3} certifies it with an
 * empty ranking-block body (as the refused mainnet blocks carry none). The held closure is {@link
 * #CLOSURE_TXS} transactions resolving {@code 2 x SCRIPT} bytes each.
 */
final class Regression_fork_judge_closure_leg_skips_rb_block_caps {

  private static final byte[] SEED = filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  private static final byte[] EB = filled(32, 0x0E);
  private static final long ANNOUNCE_SLOT = 310;

  /** Native timelocks this big back the two referenced outputs (see {@link #bigTimelock}). */
  private static final int SIGS_PER_SCRIPT = 2_903;

  /** Twelve closure transactions, each spending one input and referencing both scripts. */
  private static final int CLOSURE_TXS = 12;

  /** The governed per-block cap the test wires: 2 MiB, proving the Dijkstra branch is judged. */
  private static final long RB_CAP = 2_097_152L;

  private static final long COIN = 1_000_000L;

  private static final byte[] SCRIPT_A = filled(32, 0x70);
  private static final byte[] SCRIPT_B = filled(32, 0x71);

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, 8, 8);

  private final byte[] timelock = bigTimelock();

  private final Built a0 = leios(1, 100, filled(32, 1), null, false);
  private final Built a1 = leios(2, 200, a0.hash(), null, false);
  private final Built own2 = leios(3, 300, a1.hash(), null, false);

  private final Built c2 = leios(3, ANNOUNCE_SLOT, a1.hash(), EB, false);
  private final Built c3 = leios(4, 340, c2.hash(), null, true);

  /** What the closure store answers. */
  private final AtomicReference<List<byte[]>> held = new AtomicReference<>(heavyClosure());

  private final List<String> fetched = new ArrayList<>();
  private final AtomicReference<LeiosEbReuseSet> reuseAtAnchor =
      new AtomicReference<>(new LeiosEbReuseSet());

  /**
   * The entries above are the retired 3-element standalone form: they need the pre-W42 lenient
   * fold. Pin the ambient generation so suite order cannot arm W42 underneath this class.
   */
  @BeforeEach
  @AfterEach
  void pinGenerationToNone() {
    LeiosPrototype.resetForTesting();
  }

  {
    settled.put(SCRIPT_A, 0, scriptTxOut(10_000_000L), 0);
    settled.put(SCRIPT_B, 0, scriptTxOut(10_000_000L), 0);
    for (int i = 0; i < CLOSURE_TXS; i++) {
      settled.put(spendInput(i), 0, keyTxOut(COIN), 0);
    }
    for (Built b : List.of(a0, a1, own2)) {
      sink.applyBlock(b.point(), b.raw());
    }
  }

  private BranchClosures closures() {
    return new BranchClosures(
        (slot, ebHash) ->
            slot == ANNOUNCE_SLOT && Arrays.equals(ebHash, EB)
                ? Optional.ofNullable(held.get())
                : Optional.empty(),
        hash -> Optional.empty(),
        slot -> reuseAtAnchor.get().copyAtOrBelow(slot),
        (slot, ebHash) -> fetched.add(slot + ":" + java.util.HexFormat.of().formatHex(ebHash)));
  }

  private static BlockValidator validator() {
    return validator(false);
  }

  /**
   * The single-peer window refuses through {@link BlockValidator#check}, which only throws on an
   * enforcing validator — as the production node wires it ({@code enforceValidation} defaults
   * on). The gate path collects divergences instead, so it refuses under either posture.
   */
  private static BlockValidator validator(boolean enforce) {
    ProtocolParams params =
        new ProtocolParams(0, 0)
            .withRefScriptCaps(ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET, RB_CAP);
    BlockValidator v = new BlockValidator(new HashMap<>(), params, 0, enforce);
    v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    v.setEnactedProtocolMajor(() -> 12);
    return v;
  }

  private MultiPeerBranchLedgerGate gate(
      MultiPeerBranchLedgerGate.Mode mode, BranchClosures branchClosures) {
    BlockValidator v = validator();
    return MultiPeerBranchLedgerGate.configure(
        v, mode, false, new AnchoredBranchLedger(sink, v, null, null).withClosures(branchClosures));
  }

  private ChainDbReorgExecutor.BranchLedgerValidator.Verdict enforce(Built... candidate) {
    return gate(MultiPeerBranchLedgerGate.Mode.ENFORCE, closures())
        .validate(a1.point(), false, Arrays.stream(candidate).map(Built::forkBlock).toList());
  }

  // ── The defect ────────────────────────────────────────

  /**
   * Was {@code INVALID} ({@code BodyRefScriptsSizeTooBig}, refusing adoption): the fork judge
   * tallied the closure's ~2.2 MB of reference scripts against the ranking block's 2 MiB cap.
   * The certifying ranking block itself carries no transactions, exactly as the refused
   * magic-164 blocks do.
   */
  @Test
  void aClosureOverTheRbCapDoesNotRefuseItsCertifyingBlockOnAFork() {
    var verdict = enforce(c2, c3);

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        verdict.decision(),
        verdict.toString());
    assertFalse(verdict.refuse());
  }

  /**
   * The cap itself is intact for ranking blocks on the same path: a block whose <em>own</em>
   * transactions resolve past it is still refused (here and on every path).
   */
  @Test
  void aRankingBlockOverTheCapStillRefusesOnAFork() {
    Built heavy = leios(3, 320, a1.hash(), null, false, heavyBodies());

    var verdict = enforce(heavy);

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        verdict.toString());
    assertTrue(verdict.refuse());
    assertTrue(
        verdict.detail().contains("BodyRefScriptsSizeTooBig"), verdict.detail());
    assertTrue(verdict.detail().contains("2097152-byte per-block cap"), verdict.detail());
  }

  /** ... and a ranking block under it stays valid. */
  @Test
  void aRankingBlockUnderTheCapStaysValidOnAFork() {
    Built light = leios(3, 320, a1.hash(), null, false, lightBodies());

    var verdict = enforce(light);

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
        verdict.decision(),
        verdict.toString());
    assertFalse(verdict.refuse());
  }

  // ── The single-peer window ────────────────────────────────────────

  /**
   * The same false reject stalled the single-peer catch-up window: its per-leg judge ({@code
   * check}) never saw the closure context either. Was {@code REJECTED_INVALID}; the preferred
   * branch now switches.
   */
  @Test
  void theSinglePeerWindowSwitchesToABranchWithAnOverCapClosure(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 8)) {
      HeaderMonitor monitor = acceptingMonitor();
      Built own3 = leios(4, 320, own2.hash(), null, false);
      sink.applyBlock(own3.point(), own3.raw());
      for (Built b : List.of(a0, a1, own2, own3)) {
        db.addBlock(b.stored());
        monitor.check(b.header());
      }
      Built c4 =
          leios(
              5, 360, c3.hash(), null, false, spend(ConwayTx.txId(closureTxBody(0)), 0, -1, COIN));
      SinglePeerForkReorg reorg =
          new SinglePeerForkReorg(
              db,
              sink,
              true,
              new SinglePeerValidationWindow(
                  monitor, sink, validator(true), null, null, closures()));

      // The closure arrives between offers: the certifying block is first held for it (the
      // buffer is retained), then the completed branch switches — exactly the single-peer
      // catch-up flow. Holding also keeps the [c2, c3] prefix from switching early, so the
      // closure is judged with the branch (candidate-state folding), as in production.
      held.set(null);
      assertEquals(
          SinglePeerForkReorg.Result.BUFFERED, reorg.offer(c2.forkBlock(), c2.header()));
      assertEquals(
          SinglePeerForkReorg.Result.HELD_FOR_CLOSURE, reorg.offer(c3.forkBlock(), c3.header()));
      assertFalse(fetched.isEmpty(), "the hold requests the missing closure");
      held.set(heavyClosure());
      fetched.clear();
      assertEquals(
          SinglePeerForkReorg.Result.SWITCHED, reorg.offer(c4.forkBlock(), c4.header()));
      assertTrue(fetched.isEmpty(), "the held closure is used: nothing is re-fetched");
    }
  }

  // ── The incident input shape ────────────────────────────────────────

  /**
   * The refused magic-164 ranking block {@code c0c61bbc} (973 bytes on the wire) carries no
   * transactions: upstream measures the empty sequence, so the block-level total is zero however
   * large the closure it certifies is.
   */
  @Test
  void theRefusedRankingBlockCarriesNoTransactions() throws Exception {
    byte[] raw =
        Files.readAllBytes(Path.of("src/test/resources/leios/magic164-rb-c0c61bbc.cbor"));
    assertEquals(973, raw.length);
    BlockView view = BlockView.decode(raw);
    assertTrue(view.isNonSegregatedDijkstra());
    assertEquals(0, ConwayShapedBody.of(view, false).transactions().size());
  }

  // ── Fixture ────────────────────────────────────────

  /** The closure: {@link #CLOSURE_TXS} transactions, each resolving two scripts (see below). */
  private List<byte[]> heavyClosure() {
    List<byte[]> entries = new ArrayList<>(CLOSURE_TXS);
    for (int i = 0; i < CLOSURE_TXS; i++) {
      entries.add(standalone(closureTxBody(i)));
    }
    return entries;
  }

  /** The same bodies as a ranking block's own transactions (the cap still applies to those). */
  private static byte[][] heavyBodies() {
    byte[][] bodies = new byte[CLOSURE_TXS][];
    for (int i = 0; i < CLOSURE_TXS; i++) {
      bodies[i] = closureTxBody(i);
    }
    return bodies;
  }

  private static byte[][] lightBodies() {
    return new byte[][] {closureTxBody(0), closureTxBody(1)};
  }

  /** Spends {@code spendInput(i)} into {@link #COIN}, referencing both script outputs. */
  private static byte[] closureTxBody(int i) {
    return spendRef(spendInput(i), SCRIPT_A, SCRIPT_B, COIN);
  }

  private static byte[] spendInput(int i) {
    return filled(32, 0x80 + i);
  }

  /**
   * A transaction body spending {@code (spentId, 0)} into a key-locked {@code coin} output at zero
   * fee, referencing {@code (refA, 0)} and {@code (refB, 0)} (body key 18).
   */
  private static byte[] spendRef(byte[] spentId, byte[] refA, byte[] refB, long coin) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spentId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(keyTxOut(coin))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(18)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(refA)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeBytes(refB)
        .writeUInt(0)
        .toByteArray();
  }

  /**
   * A transaction body spending {@code (txId, index)} into key-locked outputs of {@code coins},
   * fee 0, with a {@code ttl} (body key 3) when it is not negative.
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
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(keyAddress())
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] keyAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(KEY_HASH, 0, address, 1, 28);
    return address;
  }

  /**
   * A {@code script_ref} output: {@code {0: address, 1: coin, 3: #6.24([0, timelock])}}. The
   * reference-script size the cap measures is the timelock's own bytes.
   */
  private byte[] scriptTxOut(long coin) {
    byte[] script =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeEncoded(timelock).toByteArray();
    byte[] scriptRef = new CborWriter().writeTag(24).writeBytes(script).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(keyAddress())
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(3)
        .writeEncoded(scriptRef)
        .toByteArray();
  }

  /** A valid native {@code all} timelock of ~92.9 kB: {@link #SIGS_PER_SCRIPT} key signatures. */
  private static byte[] bigTimelock() {
    CborWriter sigs = new CborWriter().writeArrayHeader(SIGS_PER_SCRIPT);
    for (int i = 0; i < SIGS_PER_SCRIPT; i++) {
      sigs.writeArrayHeader(2).writeUInt(0).writeBytes(filled(28, i & 0xFF));
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(3)
        .writeEncoded(sigs.toByteArray())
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
   * The standalone Dijkstra form {@code [body, witness_set, nil]}, witnessed by the fixture key
   * (as the retired-shape network serves it). The ambient generation is pinned to none below, so
   * the pre-W42 lenient fold applies these exactly as the incident chain did.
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
                .map(Regression_fork_judge_closure_leg_skips_rb_block_caps::standalone)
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
