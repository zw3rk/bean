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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The <b>real captured settled magic-164 segment loader</b> for the M9.2 divergence gate ({@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.4, §9). It reads a segment the live Leios
 * node persists under its {@code --db-dir} — the {@code ImmutableDB} RB chain ({@code
 * <dir>/immutable}) plus the durable EB-closure sidecar ({@code <dir>/eb-txs}, {@link EbTxStore},
 * #193) — walks the ranking-block chain root→tip, and replays <b>every certified Endorser Block's
 * transaction closure through the identical production validating path</b> the live P2 wiring
 * installs ({@link LeiosEbApplicator#applyEb} over a forkable {@link LedgerHandle} with the
 * authoritative {@link LedgerHandleTxApplier} → {@code DijkstraLedgerValidator}). It asserts
 * <b>zero false-reject</b> of settled/certified history: settled history is canonical, so a reject
 * of it is a bean divergence (the gate the synthetic soak also proves, but here over real bytes).
 *
 * <h2>The base-UTxO fidelity boundary (owner-gated live residue)</h2>
 *
 * The loader folds a base UTxO forward from the segment: each ranking block's own body transactions
 * and each certified EB's closure. When the segment is <b>from genesis</b> ({@link
 * ImmutableDb#holdsGenesis()}) this base is <b>complete</b> — every input an EB references was
 * created earlier in the segment — so every certified EB is strictly validated and the
 * zero-false-reject assertion is exact. A <b>mid-chain</b> segment references pre-segment UTxOs
 * that no from-segment fold can supply; a faithful base there needs a <b>real Leios ledger UTxO
 * snapshot</b>, which does not yet exist (§11). Rather than mislabel such a case a bean
 * false-reject, the loader detects an EB whose inputs are not all resolvable in the folded base and
 * counts it as an <b>unresolved-base residue</b> (see {@link Report#unresolvedBaseInputTxs()}) —
 * the owner-gated part, distinct from a genuine divergence. Closure entries that do not decode as
 * standalone Dijkstra transactions (the prototype's synthetic load / our own bare-body forge
 * payloads) are best-effort <b>skipped</b> exactly as the live fold and {@link
 * LeiosEbValidatingGate} skip them — they change no UTxO, so skipping is never a false-reject.
 *
 * <p>This is a pure, side-effect-free replay over an immutable on-disk segment (a fresh temp base
 * store, deleted on completion); it never writes the captured segment.
 *
 * <h2>Bounded heap — the periodic settle (mirrors {@link
 * com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm}'s overlay bound)</h2>
 *
 * The fold accumulates one immutable {@link LedgerHandle} overlay layer <b>per applied
 * transaction</b> ({@link LedgerHandleTxApplier} stamps a layer for every EB tx; {@link
 * #foldRbBody} / {@link #foldClosureUnvalidated} one per RB body / closure). On a real from-genesis
 * magic-164 segment (thousands of txs per certified EB over tens of thousands of ranking blocks)
 * that on-heap chain grows to millions of layers and OOMs the JVM. The live node never hits this
 * because its live UTxO ({@code SnapshotUtxoLsm}) periodically <b>settles</b> the volatile prefix
 * into durable, off-heap / on-disk {@link LsmUtxoStore} runs via {@link LedgerHandle#foldThrough} —
 * bounding the on-heap chain to the rollback window. This loader reuses that <em>identical</em>
 * production machinery: every {@code settleEveryLayers} applied layers it calls {@link
 * LedgerHandle#foldThrough} (through the current ranking block's slot, which is ≥ every applied
 * layer's slot, so the whole volatile chain folds into the LSM backing with no survivors) and
 * {@link LsmUtxoStore#compactOnce()} — exactly as {@code SnapshotUtxoLsm.apply} folds + compacts on
 * its flush cadence. Settling only <b>relocates</b> already-applied state from the on-heap chain
 * into the LSM runs a {@link LedgerHandle#lookup} falls through to, so reads — and thus the
 * resolvability / validation / false-reject classification — are byte-for-byte identical to an
 * unbounded fold; only the peak heap changes.
 */
public final class SettledSegmentReplay {

  private SettledSegmentReplay() {}

  /**
   * Default volatile-layer budget between settles. Peak on-heap chain ≈ this + one EB's txs; each
   * layer is a small immutable diff map, so 50k layers is tens of MB — well within a modest test
   * heap while keeping the fold cadence coarse (dozens of settles over a millions-of-tx segment).
   */
  public static final long DEFAULT_SETTLE_EVERY_LAYERS = 50_000;

  /** The outcome of replaying a captured segment through the production validating path. */
  public record Report(
      long rankingBlocks,
      long certifiedEbs,
      long validatedEbTxs,
      long falseRejects,
      long unresolvedBaseInputTxs,
      long skippedUndecodableTxs,
      long certRbsWithoutClosure,
      long settlePasses,
      boolean fromGenesis) {

    @Override
    public String toString() {
      return "SettledSegmentReplay[rankingBlocks="
          + rankingBlocks
          + ", certifiedEbs="
          + certifiedEbs
          + ", validatedEbTxs="
          + validatedEbTxs
          + ", falseRejects="
          + falseRejects
          + ", unresolvedBaseInputTxs="
          + unresolvedBaseInputTxs
          + ", skippedUndecodableTxs="
          + skippedUndecodableTxs
          + ", certRbsWithoutClosure="
          + certRbsWithoutClosure
          + ", settlePasses="
          + settlePasses
          + ", fromGenesis="
          + fromGenesis
          + "]";
    }
  }

  /** A registered announcement (mirrors {@code EbFoldingBlockSink.Announced}). */
  private record Announced(long announceSlot, byte[] ebHash) {}

  /**
   * Replay the captured segment at {@code segmentDir} at the default settle cadence ({@link
   * #DEFAULT_SETTLE_EVERY_LAYERS}). Accepts either a node {@code --db-dir} (whose {@code immutable}
   * / {@code eb-txs} subdirectories are used) or the {@code immutable} directory itself (then
   * {@code eb-txs} is looked for as its sibling).
   */
  public static Report replay(Path segmentDir) {
    return replay(segmentDir, DEFAULT_SETTLE_EVERY_LAYERS);
  }

  /**
   * As {@link #replay(Path)}, but with an explicit volatile-layer budget between settles — the knob
   * the multi-window settle test drives low to force several {@link LedgerHandle#foldThrough}
   * passes over a small synthetic segment.
   */
  public static Report replay(Path segmentDir, long settleEveryLayers) {
    Path immutableDir = resolveSub(segmentDir, "immutable");
    Path ebTxDir = resolveSub(segmentDir, "eb-txs");
    Path baseDir;
    try {
      baseDir = Files.createTempDirectory("leios-segment-replay-base");
    } catch (IOException e) {
      throw new IllegalStateException("could not create a temp base store for the replay", e);
    }

    try (ImmutableDb immutable = new ImmutableDb(immutableDir);
        EbTxStore ebTxs = new EbTxStore(ebTxDir);
        LsmUtxoStore baseStore = LsmUtxoStore.create(baseDir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      return replay(immutable, ebTxs, baseStore, settleEveryLayers);
    } catch (IOException e) {
      throw new IllegalStateException("replaying captured segment " + segmentDir + " failed", e);
    } finally {
      deleteRecursively(baseDir);
    }
  }

  private static Report replay(
      ImmutableDb immutable, EbTxStore ebTxs, LsmUtxoStore baseStore, long settleEveryLayers) {
    boolean fromGenesis = immutable.holdsGenesis();
    Map<String, Announced> announcers = new HashMap<>();
    LedgerHandle base = LedgerHandle.base(baseStore);

    long rankingBlocks = 0;
    long certifiedEbs = 0;
    long validatedEbTxs = 0;
    long falseRejects = 0;
    long unresolvedBaseInputTxs = 0;
    long skippedUndecodableTxs = 0;
    long certRbsWithoutClosure = 0;
    long settlePasses = 0;
    // Volatile layers accumulated since the last settle — the heap the periodic fold bounds.
    long pendingLayers = 0;

    byte[] afterHash = null; // origin
    for (Optional<ImmutableDb.StoredBlock> cur = immutable.next(null);
        cur.isPresent();
        cur = immutable.next(afterHash)) {
      ImmutableDb.StoredBlock sb = cur.get();
      afterHash = sb.hash();
      rankingBlocks++;

      LeiosFacts facts = leiosFacts(sb.body());
      // Fold this ranking block's own body transactions (best-effort) so an EB that references an
      // RB-produced output can resolve it — a real segment's RBs carry txs; the CI self-test uses
      // empty-bodied RBs.
      LedgerHandle afterRb = foldRbBody(base, sb, facts);
      if (afterRb != base) {
        pendingLayers++; // a non-empty RB body added one volatile layer
      }
      base = afterRb;

      if (facts != null) {
        if (facts.announced() != null) {
          announcers.put(HexFormat.of().formatHex(sb.hash()), facts.announced());
        }
        if (facts.certified()) {
          CertOutcome o = applyCertifiedEb(base, sb, facts, announcers, ebTxs);
          base = o.base();
          certifiedEbs += o.certifiedEbs();
          validatedEbTxs += o.validatedEbTxs();
          falseRejects += o.falseRejects();
          unresolvedBaseInputTxs += o.unresolvedBaseInputTxs();
          skippedUndecodableTxs += o.skippedUndecodableTxs();
          certRbsWithoutClosure += o.certRbsWithoutClosure();
          pendingLayers += o.layersAdded();
        }
      }

      // Periodic settle: once the on-heap volatile chain hits the budget, fold ALL of it into the
      // durable LSM backing (the current RB's slot is ≥ every applied layer's slot, so nothing
      // survives) and compact — the same fold+compact cadence SnapshotUtxoLsm.apply runs. This
      // relocates already-applied state to off-heap runs; reads (hence the classification below)
      // are
      // unchanged, only the peak heap shrinks.
      if (pendingLayers >= settleEveryLayers) {
        base = base.foldThrough(sb.slotNo());
        try {
          baseStore.compactOnce();
        } catch (IOException e) {
          throw new UncheckedIOException("compacting the replay base store failed", e);
        }
        pendingLayers = 0;
        settlePasses++;
      }
    }

    return new Report(
        rankingBlocks,
        certifiedEbs,
        validatedEbTxs,
        falseRejects,
        unresolvedBaseInputTxs,
        skippedUndecodableTxs,
        certRbsWithoutClosure,
        settlePasses,
        fromGenesis);
  }

  /** The per-certified-RB deltas: the advanced base, the counter increments, and layers added. */
  private record CertOutcome(
      LedgerHandle base,
      long certifiedEbs,
      long validatedEbTxs,
      long falseRejects,
      long unresolvedBaseInputTxs,
      long skippedUndecodableTxs,
      long certRbsWithoutClosure,
      long layersAdded) {

    /** No EB applied (orphan cert / no persisted closure), only the counter deltas differ. */
    static CertOutcome none(LedgerHandle base, long certRbsWithoutClosure) {
      return new CertOutcome(base, 0, 0, 0, 0, 0, certRbsWithoutClosure, 0);
    }
  }

  /**
   * Resolve a certifying RB's EB closure and drive it through the production validating path,
   * returning the advanced base plus the report deltas. Factored out of the walk so the walk's
   * per-block settle check runs uniformly (a {@code continue}-riddled loop would skip it); the
   * logic itself is unchanged from the inline form.
   */
  private static CertOutcome applyCertifiedEb(
      LedgerHandle base,
      ImmutableDb.StoredBlock sb,
      LeiosFacts facts,
      Map<String, Announced> announcers,
      EbTxStore ebTxs) {
    // A certifying RB: resolve the parent announcement → the announce slot → the closure.
    Announced parent =
        facts.prevHash() == null
            ? null
            : announcers.get(HexFormat.of().formatHex(facts.prevHash()));
    if (parent == null) {
      return CertOutcome.none(
          base, 0); // an orphan cert with no announcing parent — never fabricate
    }
    Optional<List<byte[]>> closure = ebTxs.get(parent.announceSlot(), parent.ebHash());
    if (closure.isEmpty() || closure.get().isEmpty()) {
      return CertOutcome.none(base, 1); // the closure was not persisted — cannot validate
    }

    List<byte[]> ebTxBytes = closure.get();
    Resolvability r = resolvability(ebTxBytes, base);
    if (r.strictlyValidatable()) {
      // Drive the EXACT production path: applyEb over a fork of the folded base with the
      // authoritative applier. All inputs resolve, so a throw here is a genuine false-reject.
      try {
        LedgerHandle applied =
            LeiosEbApplicator.applyEb(
                base,
                reconstructEb(ebTxBytes),
                closureByHash(ebTxBytes),
                new LeiosSeenTxSet(),
                new LedgerHandleTxApplier(parent.announceSlot()));
        // applyEb stamps one layer per applied tx — the count the periodic settle bounds.
        return new CertOutcome(applied, 1, r.decodable(), 0, 0, r.undecodable(), 0, r.decodable());
      } catch (ValidationException falseReject) {
        falseRejects(parent.announceSlot(), falseReject);
        // fall through: fold unvalidated so the replay continues
        return new CertOutcome(
            foldClosureUnvalidated(base, ebTxBytes, parent.announceSlot()),
            1,
            0,
            1,
            0,
            r.undecodable(),
            0,
            1);
      }
    }
    // A pre-segment input the from-segment base cannot supply — the owner-gated residue, NOT a bean
    // false-reject (a real Leios ledger snapshot would resolve it; none exists yet, §11).
    return new CertOutcome(
        foldClosureUnvalidated(base, ebTxBytes, parent.announceSlot()),
        1,
        0,
        0,
        r.decodable(),
        r.undecodable(),
        0,
        1);
  }

  private static void falseRejects(long announceSlot, ValidationException falseReject) {
    System.err.println(
        "⚠️ SETTLED-HISTORY FALSE-REJECT: certified EB at announce slot "
            + announceSlot
            + " rejected by the production validator: "
            + falseReject.getMessage());
  }

  // ---- header facts (mirrors EbFoldingBlockSink.leiosHeaderFacts)
  // --------------------------------

  private record LeiosFacts(Announced announced, boolean certified, byte[] prevHash) {}

  private static LeiosFacts leiosFacts(byte[] rawBlock) {
    try {
      BlockView view = BlockView.decode(rawBlock);
      if (!view.isDijkstra()) {
        return null;
      }
      PraosHeader header = PraosHeader.decode(view.headerCbor());
      Announced announced = null;
      if (header.leiosAnnouncement().isPresent()) {
        CborReader ann = new CborReader(MemorySegment.ofArray(header.leiosAnnouncement().get()));
        ann.readArrayHeader();
        announced =
            new Announced(
                header.slot(),
                ann.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
      }
      return new LeiosFacts(announced, header.leiosCertified(), header.prevHash().orElse(null));
    } catch (RuntimeException undecodable) {
      return null;
    }
  }

  // ---- base folding
  // --------------------------------------------------------------------------------

  /**
   * Fold a ranking block's own body transactions into the base (best-effort — a real RB carries
   * txs).
   */
  private static LedgerHandle foldRbBody(
      LedgerHandle base, ImmutableDb.StoredBlock sb, LeiosFacts facts) {
    if (facts == null) {
      return base; // non-Dijkstra body — skip (the CI self-test's RBs are Dijkstra + empty-bodied)
    }
    try {
      Map<UtxoKey, UtxoLookup> diff =
          UtxoBlockDiff.of(
              com.zw3rk.bean.consensus.runtime.ConwayShapedBody.of(
                  BlockView.decode(sb.body())));
      return diff.isEmpty() ? base : base.apply(diff, sb.slotNo());
    } catch (RuntimeException notFoldable) {
      return base; // a body we cannot shape as Conway txs contributes no UTxO here
    }
  }

  /**
   * Fold a certified EB's closure into the base without validation (residue / post-false-reject
   * path).
   */
  private static LedgerHandle foldClosureUnvalidated(
      LedgerHandle base, List<byte[]> ebTxBytes, long slot) {
    Map<UtxoKey, UtxoLookup> diff = new LinkedHashMap<>();
    for (byte[] tx : ebTxBytes) {
      Decoded d = decode(tx);
      if (d == null) {
        continue; // undecodable synthetic payload — spends/creates nothing
      }
      for (Transaction.Input in : d.inputs()) {
        diff.put(new UtxoKey(in.txId(), in.index()), UtxoLookup.TOMBSTONE);
      }
      if (!d.phase2Valid()) {
        byte[] ret = ConwayTx.rawCollateralReturn(d.rawBody());
        if (ret != null) {
          diff.put(
              new UtxoKey(d.txId(), ConwayTx.rawOutputs(d.rawBody()).size()),
              new UtxoLookup.Present(ret));
        }
        continue;
      }
      List<byte[]> outs = ConwayTx.rawOutputs(d.rawBody());
      for (int i = 0; i < outs.size(); i++) {
        diff.put(new UtxoKey(d.txId(), i), new UtxoLookup.Present(outs.get(i)));
      }
    }
    return diff.isEmpty() ? base : base.apply(diff, slot);
  }

  // ---- resolvability + decode helpers
  // ------------------------------------------------------------

  private record Resolvability(boolean strictlyValidatable, int decodable, int undecodable) {}

  /**
   * Whether every standalone tx in the closure has all inputs resolvable in the folded base plus
   * the EB's own (in-order) created outputs — the precondition for a strict {@code applyEb} (all
   * inputs present ⇒ any throw is a false-reject). A closure with a bare-body / undecodable entry
   * cannot go through {@code applyEb} (it decodes only standalone txs), so it is not strictly
   * validatable.
   */
  private static Resolvability resolvability(List<byte[]> ebTxBytes, LedgerHandle base) {
    Set<UtxoKey> scratch = new HashSet<>(); // EB-created outputs visible to later sibling txs
    int decodable = 0;
    int undecodable = 0;
    boolean allStandalone = true;
    boolean allResolvable = true;
    for (byte[] tx : ebTxBytes) {
      Decoded d = decode(tx);
      if (d == null || !d.standalone()) {
        undecodable++;
        allStandalone = false;
        if (d != null) {
          addOutputs(scratch, d); // a bare body still creates outputs a sibling may reference
        }
        continue;
      }
      decodable++;
      for (Transaction.Input in : d.inputs()) {
        UtxoKey key = new UtxoKey(in.txId(), in.index());
        if (!scratch.contains(key) && base.get(in.txId(), in.index()).isEmpty()) {
          allResolvable = false;
        }
      }
      addOutputs(scratch, d);
    }
    return new Resolvability(
        allStandalone && allResolvable && decodable > 0, decodable, undecodable);
  }

  private static void addOutputs(Set<UtxoKey> scratch, Decoded d) {
    if (!d.phase2Valid()) {
      if (ConwayTx.rawCollateralReturn(d.rawBody()) != null) {
        scratch.add(new UtxoKey(d.txId(), ConwayTx.rawOutputs(d.rawBody()).size()));
      }
      return;
    }
    int n = ConwayTx.rawOutputs(d.rawBody()).size();
    for (int i = 0; i < n; i++) {
      scratch.add(new UtxoKey(d.txId(), i));
    }
  }

  /**
   * A decoded closure tx. {@code phase2Valid} is false only for a W42 {@code block_transaction}
   * whose {@code is_valid} is false; then {@code inputs} are the collateral inputs.
   */
  private record Decoded(
      boolean standalone,
      byte[] rawBody,
      byte[] txId,
      List<Transaction.Input> inputs,
      boolean phase2Valid) {}

  private static Decoded decode(byte[] tx) {
    try {
      if (LeiosPrototype.active().atLeast(LeiosPrototype.W42) && isCborArray(tx)) {
        ConwayBlockBody.BlockTransaction block =
            ConwayBlockBody.decodeBlockTransaction(tx, TxLevelProjection.active());
        if (!block.decoded()) {
          return null;
        }
        byte[] rawBody = block.bodyBytes();
        byte[] txId = ConwayTx.txId(rawBody);
        if (!block.valid()) {
          Transaction.Collateral collateral = block.tx().collateral();
          List<Transaction.Input> inputs = collateral == null ? List.of() : collateral.inputs();
          return new Decoded(true, rawBody, txId, inputs, false);
        }
        return new Decoded(true, rawBody, txId, block.tx().inputs(), true);
      }
      if (isCborArray(tx)) {
        ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(tx);
        byte[] rawBody = decoded.rawBody();
        return new Decoded(true, rawBody, ConwayTx.txId(rawBody), decoded.body().inputs(), true);
      }
      Transaction body = ConwayTx.decodeBody(tx);
      return new Decoded(false, tx, ConwayTx.txId(tx), body.inputs(), true);
    } catch (RuntimeException undecodable) {
      return null;
    }
  }

  private static boolean isCborArray(byte[] cbor) {
    return cbor.length > 0 && new CborReader(MemorySegment.ofArray(cbor)).peekMajorType() == 4;
  }

  /** Reconstruct the EB reference list from the closure (each entry's wire hash, in EB order). */
  private static EndorserBlock reconstructEb(List<byte[]> ebTxBytes) {
    List<EndorserBlock.TxRef> refs = new ArrayList<>(ebTxBytes.size());
    for (byte[] tx : ebTxBytes) {
      refs.add(new EndorserBlock.TxRef(Blake2b.hash256(tx), tx.length));
    }
    return new EndorserBlock(refs);
  }

  private static Map<String, byte[]> closureByHash(List<byte[]> ebTxBytes) {
    Map<String, byte[]> m = new LinkedHashMap<>();
    for (byte[] tx : ebTxBytes) {
      m.put(HexFormat.of().formatHex(Blake2b.hash256(tx)), tx);
    }
    return m;
  }

  // ---- path + filesystem helpers
  // -----------------------------------------------------------------

  private static Path resolveSub(Path segmentDir, String sub) {
    Path child = segmentDir.resolve(sub);
    if (Files.isDirectory(child)) {
      return child;
    }
    // segmentDir may already BE the immutable dir; then eb-txs is its sibling.
    if (segmentDir.getFileName() != null
        && segmentDir.getFileName().toString().equals("immutable")) {
      Path sibling = segmentDir.resolveSibling(sub);
      if (Files.isDirectory(sibling) || sub.equals("immutable")) {
        return sub.equals("immutable") ? segmentDir : sibling;
      }
    }
    return child; // let the store open (and fail clearly) if it is genuinely absent
  }

  private static void deleteRecursively(Path dir) {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                  // best-effort temp cleanup — a leftover base store is harmless
                }
              });
    } catch (IOException ignored) {
      // best-effort
    }
  }
}
