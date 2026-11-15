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
package com.zw3rk.bean.consensus.utxo;

import com.zw3rk.bean.consensus.runtime.StandaloneTxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The pure block→forward-diff fold (ADR-0023 L2.3 A1): a Conway block becomes the {@code
 * Map<UtxoKey, UtxoLookup>} that {@link com.zw3rk.bean.storage.LedgerHandle#apply} consumes as
 * one immutable overlay layer. Every <b>created</b> output maps to a {@link UtxoLookup.Present} of
 * its raw Conway TxOut bytes (the block's bytes, not re-encoded), every <b>spent</b> input to a
 * {@link UtxoLookup.Tombstone}. These are not the bytes a stock node serves: it answers {@code
 * GetUTxO*} with {@code EncCBOR} of the decoded output, so the N2C serve path re-encodes each entry
 * ({@link com.zw3rk.bean.ledger.conway.StockTxOut}, WS80).
 *
 * <p>The fold is in transaction order with <b>newest-wins</b> (a later put overwrites an earlier
 * one for the same key), so the returned map is the block's <i>net</i> effect: an output created
 * and then spent within the same block ends as a {@code Tombstone}, exactly as the layered lookup
 * would resolve it. This mirrors the observable result of {@link SnapshotUtxoLsm#apply} — which
 * there cancels an in-block create-then-spend by dropping the unflushed memtable entry; both leave
 * the key absent in the live view.
 *
 * <p>It honours the Conway {@code is_valid} flag identically to {@code SnapshotUtxoLsm.apply}: a
 * valid transaction spends {@code tx.inputs()} and creates {@code rawOutputs}; an <b>invalid</b>
 * (phase-2-failed) transaction spends only its collateral inputs and, if it carries a
 * collateral-return output, creates that single output at index {@code |outputs|} (the Babbage
 * collateral-return rule). A {@code valid=false} transaction with no (or empty) collateral
 * contributes nothing.
 *
 * <p>Pure and side-effect-free: it reads only the supplied {@code body} and returns a fresh map; it
 * mutates neither its inputs nor any shared state. The map's {@code Present} values reference the
 * block's raw bytes (not copied) — treat them as read-only, as the rest of the UTxO path does.
 */
public final class UtxoBlockDiff {

  private static final System.Logger LOG = System.getLogger(UtxoBlockDiff.class.getName());

  private UtxoBlockDiff() {}

  /**
   * The net forward diff of {@code body}: a key→change map ({@code Present} for created outputs,
   * {@code Tombstone} for spent inputs), folded in transaction order (newest-wins). An empty block
   * yields an empty map. Insertion order is deterministic (a {@link LinkedHashMap}) for stable
   * iteration in callers and tests.
   */
  public static Map<UtxoKey, UtxoLookup> of(ConwayBlockBody body) {
    return of(body, List.of());
  }

  /**
   * {@link #of(ConwayBlockBody)} under an explicit {@link TxLevelProjection} — the per-level form
   * the Dijkstra {@code sub_transactions} fold needs. Pure; for tests and callers that would rather
   * pass the projection than rely on the process-wide armed one.
   */
  public static Map<UtxoKey, UtxoLookup> of(ConwayBlockBody body, TxLevelProjection levels) {
    return of(body, List.of(), levels);
  }

  /**
   * The net forward diff of a Leios <b>Ranking Block</b> ({@code rbBody}, its four Conway-shaped
   * body segments) <b>together with the transactions of the Endorser Block it applies</b> ({@code
   * endorserBlockTxBodies} — the raw Conway-shaped tx bodies the RB's announced/certified {@link
   * com.zw3rk.bean.network.protocols.leios.EndorserBlock} references, fetched by hash over the
   * Leios protocol; see {@link com.zw3rk.bean.consensus.leios.LeiosEbApplicator}).
   *
   * <p><b>Why this exists (the from-genesis UTxO Leios gap, #129).</b> On a Linear-Leios net
   * (magic-164) most transactions are carried by <em>Endorser Blocks</em>, not by the ranking
   * block's own {@code tx_bodies} segment — the RB header only <em>announces/certifies</em> the EB
   * (its hash + size), whose bodies diffuse separately. Folding the ranking block alone therefore
   * <b>misses every EB-only transaction</b>: their spends never tombstone their inputs, so bean's
   * live UTxO keeps a coin the network has already consumed and will build (and diffuse) a
   * double-spend. Verified on magic-164: input {@code 01c5d93d…#0} was spent by a tx in the EB
   * announced by ranking block 100700 ({@code announced_eb ed1ce3a8…}, 28 407 B) — present in
   * <em>no</em> ranking block's {@code tx_bodies} — yet bean served it as unspent and forged the
   * BEAN2 double-spend the network rejected. This overload lets the follow path apply the EB's
   * spends once it has fetched the bodies (the fetch wiring is the separate follow-on; {@code
   * --leios-wire none} opens no Leios protocol, so it never fetches — see {@code
   * lode/research/leios/from-genesis-utxo-eb-gap.md}).
   *
   * <p><b>G16 — the closure first, then the ranking block.</b> The EB's transactions are folded
   * first (in reference order), then the RB's own transactions (in tx order), all newest-wins into
   * one net diff. This is upstream's order: ouroboros-consensus {@code 840e789b} {@code
   * Storage/LedgerDB/Forker.hs:676-687} ({@code ApplyVal}) resolves and applies the closure onto
   * the parent state ({@code resolveAndApplyLeiosClosure}), then {@code tickThenApply}s the block
   * onto the state after the closure, and returns {@code prependDiffs lcaClosureDiff blockDiff};
   * the reapply arm ({@code :602-622}, {@code tickThenReapply ... lsAfterEB}) is the same, as is
   * {@code 27fa649} {@code :651-662}. So an output an EB-closure transaction creates and a
   * ranking-block transaction spends nets to a {@code Tombstone} — folding the RB first let the
   * EB's later {@code Present} overwrite that spend and resurrect the output. The reverse
   * dependency (an EB entry spending an output this RB creates) cannot occur on a chain upstream
   * accepts: the closure is resolved against the parent, which does not hold the RB's outputs, so
   * the fold leaves the RB's output {@code Present}, as a closure that never saw it would. The σ
   * fold ({@code LedgerStateTracker}), the governance fold ({@code GovernanceTracker}) and the
   * accounting provider already fold in this order. Each EB transaction arrives in its standalone
   * wire form, which is also what our own forge publishes (N27); {@link #applyEndorserTx} still
   * reads a bare body too (the #129 unit vectors). Below W42 a 4-element entry whose {@code
   * is_valid} is {@code false} is rejected (P2b). Under W42 that entry is a {@code
   * block_transaction} and the flag takes the collateral path. A CertRB's wire body is empty
   * ({@code Forker.hs:632-633}), so for it the order changes nothing; it matters for a non-empty
   * body folded with a closure. {@code CollateralFeeRecorder} prices collateral in this sink's
   * order (closure entries, then ranking-block transactions).
   *
   * <p><b>#172-B — whole-closure refusal under W42.</b> This overload delegates to {@link
   * #of(ConwayBlockBody, List, TxLevelProjection, LeiosPrototype)} with {@link
   * LeiosPrototype#active()}, so under W42 a closure entry that fails to decode/apply refuses the
   * whole closure (never applied in part). Below W42 a single EB payload that fails to decode/apply
   * (the magic-164 prototype diffuses synthetic load that hash-verifies but is not a Conway
   * transaction) is <b>skipped</b>, never propagated: one poison tx must not tear down the follow
   * (it would otherwise wedge the follower in a crash → reconnect → re-crash loop and drift the tip
   * behind).
   */
  public static Map<UtxoKey, UtxoLookup> of(
      ConwayBlockBody rbBody, List<byte[]> endorserBlockTxBodies) {
    return of(rbBody, endorserBlockTxBodies, TxLevelProjection.active());
  }

  /**
   * {@link #of(ConwayBlockBody, List)} under an explicit {@link TxLevelProjection}. Every
   * transaction the projection calls a hierarchy ({@code sub_transactions}, Dijkstra body key 23)
   * is folded <b>level by level, sub levels first in wire order, then the parent</b>, each level's
   * outputs filed under <b>that level's own</b> TxId; every other transaction takes the
   * single-level path below unchanged.
   */
  public static Map<UtxoKey, UtxoLookup> of(
      ConwayBlockBody rbBody, List<byte[]> endorserBlockTxBodies, TxLevelProjection levels) {
    return of(rbBody, endorserBlockTxBodies, levels, LeiosPrototype.active());
  }

  /**
   * {@link #of(ConwayBlockBody, List, TxLevelProjection)} under an explicit generation. Under W42
   * each closure entry is a {@code block_transaction}, and a refusal propagates: the closure is not
   * applied in part. Below W42 a payload that does not decode is still skipped (#172-B).
   */
  public static Map<UtxoKey, UtxoLookup> of(
      ConwayBlockBody rbBody,
      List<byte[]> endorserBlockTxBodies,
      TxLevelProjection levels,
      LeiosPrototype prototype) {
    Map<UtxoKey, UtxoLookup> diff = new LinkedHashMap<>();
    // G16: the closure onto the parent first, then the ranking block's own transactions
    // (ouroboros-consensus 840e789b Forker.hs:676-687, prependDiffs lcaClosureDiff blockDiff).
    boolean w42 = prototype.atLeast(LeiosPrototype.W42);
    for (byte[] ebTx : endorserBlockTxBodies) {
      if (w42) {
        applyEndorserTx(ebTx, diff, levels, prototype);
        continue;
      }
      try {
        applyEndorserTx(ebTx, diff, levels, prototype);
      } catch (RuntimeException notApplicable) {
        // #172-B: a synthetic / non-Conway EB payload (the magic-164 Leios prototype injects
        // load transactions that hash-verify against the EB references but never parse as Conway)
        // must NEVER propagate out of the fold — else one poison EB tx wedges the follower in a
        // crash → 5 s-reconnect → re-crash loop (it resumes at the same still-un-applied block),
        // drifting the tip 30-151 s behind wall-clock and forging on a stale tip (it orphans).
        // Best-effort skip, exactly as LedgerStateTracker.applyTxBody (the CertState/σ fold) and
        // MempoolPruneBlockSink already do; a real EB spend decodes and still tombstones its input.
        LOG.log(
            System.Logger.Level.WARNING,
            "utxo-fold: skipping EB tx that failed to decode/apply: " + notApplicable);
      }
    }
    for (ConwayBlockBody.BlockTransaction bt : rbBody.transactions()) {
      applyTx(bt, diff, levels);
    }
    return diff;
  }

  /**
   * Fold one Endorser-Block transaction into {@code diff}: spend every input (a {@link
   * UtxoLookup#TOMBSTONE}) and create every output (a {@link UtxoLookup.Present} of its verbatim
   * raw bytes at index {@code 0..|outputs|-1}). Newest-wins, like the block fold.
   *
   * <p><b>#172-B — accept both wire shapes.</b> The EB layer diffuses <b>standalone Conway
   * transactions</b> ({@code serialize' tx = [body, witness_set, valid, auxiliary_data]}, a CBOR
   * <b>array</b>) — the form {@link ConwayTx#decodeTransaction} and {@code LeiosEbTx.inspect}
   * document — whereas the #129 unit vectors (and, until N27, our own EB forge) hand a bare
   * <b>transaction body map</b>. The prior fold assumed the map form and called {@code decodeBody}
   * unconditionally, so a standalone transaction crashed it with {@code "expected major type 5 but
   * found major type 4"} and tore down the follow. We now sniff the top-level CBOR major type: an
   * <b>array</b> is the full standalone tx (extract its body bytes and honour {@code is_valid}); a
   * <b>map</b> is a bare body (always valid). {@code txId} is over the <em>body</em> bytes in both
   * cases (the canonical key its outputs use), so a later spend of an EB-created output tombstones
   * correctly.
   *
   * <p><b>P2b — the below-W42 Dijkstra decode contract</b> ({@code
   * lode/plan/leios-fork-recovery.md}). Below W42 an EB closure entry is a Dijkstra {@code
   * transaction_mempool}: either the 3-element {@code transaction}, or the backwards-compatible
   * 4-element form whose {@code is_valid} is the <b>literal {@code true}</b>. {@code false} appears
   * in no below-W42 Dijkstra rule — phase-2 invalidity moved to the block-level {@code
   * invalid_transactions} index set — so an entry carrying {@code is_valid = false} is not a
   * Dijkstra transaction at all and is <b>rejected</b> by the arm below the W42 return (the
   * caller's #172-B best-effort skip then logs it). Under W42 the generation overload returns first
   * and applies the 4-element {@code block_transaction}, including {@code is_valid = false}, as
   * collateral. Applying Conway's collateral rule below W42, as this used to, both diverged the
   * state and made the fold disagree with Gate B — see {@code
   * lode/research/leios/eb-park-cascade.md} hole 1. Package-visible for the diff test.
   */
  static void applyEndorserTx(byte[] ebTx, Map<UtxoKey, UtxoLookup> diff) {
    applyEndorserTx(ebTx, diff, TxLevelProjection.active(), LeiosPrototype.active());
  }

  /**
   * {@link #applyEndorserTx(byte[], Map)} under an explicit {@link TxLevelProjection}. An EB
   * closure entry the projection folds as levels (key 23, or a single-level body carrying key 24 to
   * 27) folds level by level; the magic-164 key-23 wedge of 2026-09-16 arrived on exactly this
   * route two hours before it arrived in a ranking block.
   */
  static void applyEndorserTx(
      byte[] ebTx, Map<UtxoKey, UtxoLookup> diff, TxLevelProjection levels) {
    applyEndorserTx(ebTx, diff, levels, LeiosPrototype.active());
  }

  /**
   * {@link #applyEndorserTx(byte[], Map, TxLevelProjection)} under an explicit generation. Under
   * W42 the entry is a 4-element {@code block_transaction} and {@code is_valid = false} takes the
   * same collateral path as a ranking-block transaction. Below W42 the mempool envelope is
   * unchanged, and {@code is_valid = false} is still refused.
   */
  static void applyEndorserTx(
      byte[] ebTx,
      Map<UtxoKey, UtxoLookup> diff,
      TxLevelProjection levels,
      LeiosPrototype prototype) {
    if (prototype.atLeast(LeiosPrototype.W42)) {
      applyTx(ConwayBlockBody.decodeBlockTransaction(ebTx, levels), diff, levels);
      return;
    }
    // A Dijkstra sub_transactions hierarchy cannot be routed through ConwayTx.decodeTransaction /
    // decodeBody at all — the Conway decoder refuses body key 23 — so the envelope is opened
    // STRUCTURALLY first and the hierarchy branch taken before any Conway body decode. On
    // magic-164 this payload class arrived on the EB route (2026-09-16T19:04:35Z) two hours before
    // it arrived in a ranking block, so this is not the hypothetical half of the fold.
    // One structural opening per entry: the body, the flag and the parts below all come out
    // of this single split instead of re-splitting per consumer.
    StandaloneTxEnvelope.Opened opened = StandaloneTxEnvelope.open(ebTx);
    if (levels.foldsAsLevels(opened.rawBody())) {
      if (!opened.valid()) {
        throw new IllegalStateException(
            "Endorser-Block closure entry carries is_valid=false, which no Dijkstra transaction"
                + " rule admits (phase-2 invalidity is a block-level invalid_transactions index"
                + " set)");
      }
      applyLevels(levels.levelsOf(opened.rawBody()), true, diff);
      return;
    }
    Transaction tx;
    byte[] rawBody;
    if (isCborArray(ebTx)) {
      // Standalone transaction wire form — decode it and recover the body bytes. A 4-element form
      // must carry is_valid == true (Dijkstra transaction_mempool); anything else is not
      // admissible. The envelope was already split above, so decode from its parts directly.
      ConwayTx.DecodedTransaction decoded =
          opened.parts() != null
              ? ConwayTx.decodeTransactionParts(opened.parts())
              : ConwayTx.decodeTransaction(ebTx);
      if (!decoded.valid()) {
        throw new IllegalStateException(
            "Endorser-Block closure entry carries is_valid=false, which no Dijkstra transaction"
                + " rule admits (phase-2 invalidity is a block-level invalid_transactions index"
                + " set)");
      }
      tx = decoded.body();
      rawBody = decoded.rawBody();
    } else {
      // Bare transaction body map (the #129 vectors; our own EB forge served this shape until N27)
      // — always valid, no collateral.
      rawBody = ebTx;
      tx = ConwayTx.decodeBody(ebTx);
    }
    // The decoded transaction carries its own id (Blake2b-256 of this same raw body): no
    // second hash pass.
    byte[] txId = tx.txId();
    for (Transaction.Input in : tx.inputs()) {
      diff.put(new UtxoKey(in.txIdReadOnly(), in.index()), UtxoLookup.TOMBSTONE);
    }
    List<byte[]> outs = ConwayTx.rawOutputs(rawBody);
    for (int i = 0; i < outs.size(); i++) {
      diff.put(new UtxoKey(txId, i), new UtxoLookup.Present(outs.get(i)));
    }
  }

  /**
   * True iff {@code cbor} begins with a CBOR array header (major type 4) — the standalone-tx form.
   */
  private static boolean isCborArray(byte[] cbor) {
    return cbor != null && cbor.length > 0 && ((cbor[0] & 0xff) >>> 5) == 4;
  }

  /**
   * The forward diff of the given {@linkplain TxLevelProjection.TxLevel levels}. When {@code valid}
   * is true, every level's spends and creates are folded; when {@code valid} is false, only the
   * parent's collateral moves, which is the diff a W42 closure folds for {@code is_valid = false}.
   */
  public static Map<UtxoKey, UtxoLookup> ofLevels(
      List<TxLevelProjection.TxLevel> levels, boolean valid) {
    Map<UtxoKey, UtxoLookup> diff = new LinkedHashMap<>();
    applyLevels(levels, valid, diff);
    return diff;
  }

  /**
   * Fold one transaction's UTxO changes into {@code diff} (in place), matching {@link
   * SnapshotUtxoLsm#apply}'s per-transaction handling of the {@code is_valid} flag. Spent inputs
   * become {@link UtxoLookup#TOMBSTONE}, created outputs become {@link UtxoLookup.Present}; later
   * puts shadow earlier ones for the same key (newest-wins), so a create-then-spend within the
   * block nets to a {@code Tombstone}.
   */
  static void applyTx(ConwayBlockBody.BlockTransaction bt, Map<UtxoKey, UtxoLookup> diff) {
    applyTx(bt, diff, TxLevelProjection.active());
  }

  /**
   * {@link #applyTx(ConwayBlockBody.BlockTransaction, Map)} under an explicit {@link
   * TxLevelProjection}: a transaction the projection calls a hierarchy, or a raw-parts transaction
   * it claims ({@link TxLevelProjection#claimsRawParts}), is folded level by level, everything else
   * exactly as before.
   */
  static void applyTx(
      ConwayBlockBody.BlockTransaction bt,
      Map<UtxoKey, UtxoLookup> diff,
      TxLevelProjection levels) {
    if (levels.isHierarchy(bt.bodyBytes())
        || (!bt.decoded() && levels.claimsRawParts(bt.bodyBytes(), bt.witnessBytes()))) {
      // A body the projection folds as levels (key 23, or keys 24 to 27), or from rc-2026w41 on a
      // single-level transaction whose only Dijkstra novelty is its witness set (one level). The
      // Conway decoder
      // refuses it — ConwayBlockBody CONTAINS that refusal, so bt.decoded() is false and bt.tx() is
      // an inert placeholder — but the projection can read every level off the verbatim bytes. Fold
      // them; the branch below is unreachable for this transaction.
      List<TxLevelProjection.TxLevel> hierarchy;
      try {
        hierarchy = levels.levelsOf(bt.bodyBytes());
      } catch (RuntimeException refused) {
        // The projection refuses this hierarchy (a malformed body, or a fail-closed sub-level
        // refusal: a prototype-2026w35 sub level's withdrawal, certificates or governance, which
        // that generation does not fold — see DijkstraLedgerValidator#conwayLevels). Skip it whole,
        // exactly as the contained-transaction branch below does, and for the same reason:
        // half-applying a hierarchy drifts this sink away from the σ fold, which counts and
        // quarantines on the very same refusal.
        LOG.log(
            System.Logger.Level.WARNING,
            "utxo-fold: skipping a multi-level transaction bean refuses to fold (its inputs stay"
                + " unspent and its outputs uncreated at every level; the σ-fold census counts the"
                + " same transaction): "
                + refused);
        return;
      }
      applyLevels(hierarchy, bt.valid(), diff);
      return;
    }
    if (!bt.decoded()) {
      // A transaction ConwayBlockBody CONTAINED because this era's decoder refused its body (see
      // ConwayBlockBody#pair). Skip it whole — the same all-or-nothing drop LedgerStateTracker's σ
      // fold takes for the same transaction, and the same one the EB path above already takes for a
      // payload it cannot parse. Half-applying it (its raw outputs are readable without a decode,
      // its inputs are not) would create the outputs while leaving the inputs unspent, which drifts
      // this sink AWAY from σ — the #159 class — on top of the divergence already counted. The
      // census quarantines forging either way; matching the σ fold at least keeps the two halves
      // telling the same story.
      LOG.log(
          System.Logger.Level.WARNING,
          "utxo-fold: skipping a block transaction bean cannot decode (its inputs stay unspent and"
              + " its outputs uncreated; the σ-fold census counts the same transaction): "
              + bt.decodeFailure());
      return;
    }
    // The id is always hashed from the body bytes here: a BlockTransaction's paired
    // Transaction is not guaranteed to carry the hash (test fixtures pair shorthand
    // transactions with real bodies), so the decode cannot be trusted for the key.
    byte[] txId = ConwayTx.txId(bt.bodyBytes());
    if (bt.valid()) {
      for (Transaction.Input in : bt.tx().inputs()) {
        diff.put(new UtxoKey(in.txIdReadOnly(), in.index()), UtxoLookup.TOMBSTONE);
      }
      List<byte[]> outs = ConwayTx.rawOutputs(bt.bodyBytes());
      for (int i = 0; i < outs.size(); i++) {
        diff.put(new UtxoKey(txId, i), new UtxoLookup.Present(outs.get(i)));
      }
    } else {
      // A phase-2-invalid transaction consumes its collateral and (if present) produces the
      // collateral-return output at index = the number of regular outputs (Babbage rule).
      Transaction.Collateral col = bt.tx().collateral();
      if (col != null && !col.isEmpty()) {
        for (Transaction.Input in : col.inputs()) {
          diff.put(new UtxoKey(in.txIdReadOnly(), in.index()), UtxoLookup.TOMBSTONE);
        }
        byte[] ret = ConwayTx.rawCollateralReturn(bt.bodyBytes());
        if (ret != null) {
          diff.put(new UtxoKey(txId, bt.tx().outputs().size()), new UtxoLookup.Present(ret));
        }
      }
    }
  }

  /**
   * Fold one transaction's <b>levels</b> into {@code diff} — the Dijkstra {@code sub_transactions}
   * rule, measured against cardano-ledger @ {@code 9edd1c664…} (the deployed Musashi pin; see
   * {@code lode/plan/dijkstra-sub-transaction-fold.md}).
   *
   * <p><b>Each level's outputs are filed under THAT level's own TxId</b>, never the parent's. This
   * is the whole point of the increment and the one thing that must not be got wrong: {@code
   * Rules/SubUtxo.hs:268} calls {@code updateUTxOStateNoFees} with the <em>sub</em> body, which
   * reaches {@code txouts} ({@code Shelley/Rules/Utxo.hs:621} → {@code State/UTxO.hs:158}) whose
   * {@code transId = txIdTxBody txBody} is {@code hashAnnotated} of that body alone ({@code
   * Core.hs:656}). A fold that attributed a sub output to the parent id would produce a UTxO that
   * is internally consistent and wrong, and would only surface when somebody spent a sub output —
   * by which point the node has built on a divergent state for an unknown number of blocks.
   *
   * <p><b>{@code is_valid = false} suppresses every level.</b> The parent's flag reaches each sub
   * level through {@code SubLedgerEnv} ({@code Rules/Ledger.hs:384} → {@code
   * Rules/SubLedger.hs:291}) and {@code dijkstraSubUtxoTransition} returns the state unchanged when
   * it is false ({@code Rules/SubUtxo.hs:265-278}). So an invalid hierarchy produces no UTxO effect
   * at any level; only the <b>parent's</b> collateral moves, under the same Babbage
   * collateral-return rule a single-level transaction uses (a sub body cannot carry collateral at
   * all — keys 13/16/17 are refused at decode).
   *
   * <p>Order is the wire order the projection returns — sub levels first, parent last. For the UTxO
   * half it happens not to matter (DECIDE has already rejected both intra-parent chaining and
   * cross-level double-spend, so the levels' key sets are disjoint), but it is what the σ and
   * certificate halves genuinely require, so the two folds stay in step.
   */
  private static void applyLevels(
      List<TxLevelProjection.TxLevel> levels, boolean valid, Map<UtxoKey, UtxoLookup> diff) {
    if (valid) {
      for (TxLevelProjection.TxLevel level : levels) {
        for (Transaction.Input in : level.tx().inputs()) {
          diff.put(new UtxoKey(in.txIdReadOnly(), in.index()), UtxoLookup.TOMBSTONE);
        }
        List<byte[]> outs = level.rawOutputs();
        for (int i = 0; i < outs.size(); i++) {
          diff.put(new UtxoKey(level.txId(), i), new UtxoLookup.Present(outs.get(i)));
        }
      }
      return;
    }
    TxLevelProjection.TxLevel parent = levels.get(levels.size() - 1);
    Transaction.Collateral col = parent.tx().collateral();
    if (col == null || col.isEmpty()) {
      return;
    }
    for (Transaction.Input in : col.inputs()) {
      diff.put(new UtxoKey(in.txIdReadOnly(), in.index()), UtxoLookup.TOMBSTONE);
    }
    byte[] ret = ConwayTx.rawCollateralReturn(parent.rawBody());
    if (ret != null) {
      diff.put(
          new UtxoKey(parent.txId(), parent.tx().outputs().size()), new UtxoLookup.Present(ret));
    }
  }
}
