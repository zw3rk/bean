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
package com.zw3rk.bean.ledger.conway;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The <b>fold-ordered levels</b> of one transaction body — the seam that teaches an era-agnostic
 * apply path how to fold a Dijkstra {@code sub_transactions} hierarchy (body key 23) without
 * learning anything about Dijkstra.
 *
 * <p><b>Why this interface exists, and why it lives here.</b> {@code consensus} and {@code
 * ledger-dijkstra} are BOTH layer 4 in {@code config/architecture/module-layers.tsv}, and ADR-0009
 * forbids an edge between equal layers in <em>any</em> scope ({@code
 * scripts/check-dependency-direction.sh} rule R4 classifies {@code runtimeOnly} as production), so
 * a consensus fold cannot call the Dijkstra decoder directly. It can call <b>this</b>: a {@code
 * ledger-conway} (layer 3) type both sides already depend on downward. The implementation lives in
 * {@code ledger-dijkstra}; {@code node-app} (layer 6) {@linkplain #arm arms} it at boot. Zero new
 * dependency edges. This is the {@link AdmissionRules} precedent, in the opposite direction.
 *
 * <h2>The rules this seam encodes (all measured against cardano-ledger @ {@code 9edd1c664…}, the
 * deployed Musashi pin — see {@code lode/plan/dijkstra-sub-transaction-fold.md})</h2>
 *
 * <ol>
 *   <li><b>Order</b> — sub levels run FIRST, sequentially, in CBOR wire order, then the parent
 *       ({@code Dijkstra/Rules/Ledger.hs:373-387}, {@code Rules/SubLedgers.hs:128-135}). Depth is
 *       exactly two: a {@code sub_transaction_body} carries no key 23.
 *   <li><b>Identity</b> — a sub level's outputs key under the <b>SUB body's own</b> {@code txId},
 *       never the parent's ({@code Rules/SubUtxo.hs:268} → {@code Shelley/Rules/Utxo.hs:621} →
 *       {@code State/UTxO.hs:158} → {@code Core.hs:656}: {@code txouts} hashes the level's own
 *       annotated body). Getting this wrong is a silent chain divergence that only surfaces when
 *       somebody spends a sub output.
 *   <li><b>Fee</b> — the fee is the parent's alone; a sub body cannot even carry key 2 ({@code
 *       Shelley/Rules/Utxo.hs:602}, {@code updateUTxOStateNoFees}). {@link TxLevel#feeBearing} says
 *       so explicitly rather than leaving a fold to infer it from a zero.
 *   <li><b>Conservation is aggregate</b>, checked once at the parent ({@code
 *       Dijkstra/Rules/Utxo.hs:381}). An individual level does <em>not</em> conserve, so a fold
 *       site that asserts per-transaction conservation must be taught to check the hierarchy as one
 *       unit or it false-rejects every legal hierarchy.
 * </ol>
 *
 * <h2>{@link #foldsAsLevels} is what keeps every Conway path byte-identical</h2>
 *
 * <p>A fold site asks {@code foldsAsLevels(rawBody)} and runs its existing single-level Conway
 * decode when the answer is {@code false}. {@link #isHierarchy} stays the narrower question (key
 * 23, more than one level). A single-level body can still carry a Dijkstra-only key (24 to 27) that
 * the Conway decoder refuses; leaving that body on the Conway path counts a σ drop for a
 * transaction the era accepted. The default of {@code foldsAsLevels} is {@code isHierarchy}, so
 * {@link #CONWAY} and a projection that does not override it keep today's path. A Conway body, a
 * pre-Conway body, and a Dijkstra body with none of keys 23 to 27 still never enter the level loop.
 * That is why this seam does not carry the {@code preConway} value domain: the identity case never
 * goes through it.
 *
 * @see AdmissionRules
 */
public interface TxLevelProjection {

  /**
   * Does {@code rawBody} carry more than one level — i.e. is it a transaction whose fold this
   * projection changes? {@link #CONWAY} always answers {@code false}; the Dijkstra implementation
   * answers {@code true} exactly for a top-level body carrying {@code sub_transactions} (key 23).
   *
   * <p>Cheap by contract: a fold site calls this for <em>every</em> transaction, so it must not do
   * more than scan the body's top-level map keys. It must never throw on a body {@link #levelsOf}
   * would refuse — a malformed body is {@code levelsOf}'s refusal to make, at the one place the
   * caller has a containment path for it.
   */
  boolean isHierarchy(byte[] rawBody);

  /**
   * Does a fold apply {@code rawBody} through {@link #levelsOf} rather than the Conway decoder?
   *
   * <p>{@link #isHierarchy} answers "more than one level" (key 23). This answers the routing
   * question. A single-level body that carries a Dijkstra-only key (24 to 27) is one level, and the
   * Conway decoder still refuses it; the fold has to project it or it counts a σ drop. The default
   * is {@link #isHierarchy}, so {@link #CONWAY} and every projection that does not override this
   * keeps today's single-level path.
   *
   * <p>Cheap and total by the same contract as {@link #isHierarchy}: a key scan, and it never
   * throws. Refusal stays {@link #levelsOf}'s job.
   */
  default boolean foldsAsLevels(byte[] rawBody) {
    return isHierarchy(rawBody);
  }

  /**
   * Does a fold fold, through {@link #levelsOf}, a transaction of a Dijkstra block that {@link
   * ConwayBlockBody} kept as raw parts ({@code decoded() == false}: the Conway decoder refused it
   * and {@link #requireEraDecodes} read it)? A raw-parts transaction this answers {@code false} for
   * is skipped by the folds and counted by the σ-fold census, which keeps forging vetoed.
   *
   * <p>True for whatever {@link #foldsAsLevels} claims, which defaults to a hierarchy ({@link
   * #isHierarchy}), so {@link #CONWAY} and every projection that does not override this claim
   * exactly what they claimed before. The Dijkstra implementation also claims, from {@code
   * rc-2026w41} on, a single-level transaction whose Dijkstra novelty is only in its witness set (a
   * guarding redeemer, or Plutus V4 witness scripts): its body is Conway-shaped and folds as one
   * level, exactly as cardano-ledger applies it.
   *
   * <p>Cheap and total by the same contract as {@link #isHierarchy}: it never throws.
   *
   * @param rawBody the verbatim {@code transaction_body}
   * @param rawWitnessSet the verbatim {@code transaction_witness_set}, or {@code null} when the
   *     caller holds a bare body
   */
  default boolean claimsRawParts(byte[] rawBody, byte[] rawWitnessSet) {
    return foldsAsLevels(rawBody);
  }

  /**
   * Whether the block-path phase-1 judge decides a raw-parts transaction. Defaults to {@link
   * #claimsRawParts}. The Dijkstra projection splits the two: from prototype-2026w36 the fold
   * claims a guarding redeemer so an adopted body is applied, and the judge still skips it until
   * rc-2026w41, because typing that redeemer is deferred and a phase-1 refusal would reject a block
   * the chain already adopted.
   *
   * <p>Cheap and total, and it never throws.
   */
  default boolean judgesRawParts(byte[] rawBody, byte[] rawWitnessSet) {
    return claimsRawParts(rawBody, rawWitnessSet);
  }

  /**
   * The redeemers of {@code rawBody}'s sub-transactions, which {@code getTotalExUnits} adds to the
   * top's own at W42 (cardano-ledger {@code 9df9f98c}, {@code Dijkstra/Tx.hs:417-422}).
   *
   * <p>The default is empty, so {@link #CONWAY} and a projection that does not override this keep
   * the top-only sum. The Dijkstra implementation returns the sub-transaction redeemers at W42 and
   * empty before that. A body it cannot read throws; the caller decides whether that refuses the
   * transaction or drops it.
   */
  default List<WitnessSet.Redeemer> subTransactionRedeemers(byte[] rawBody) {
    return List.of();
  }

  /**
   * The fold-ordered levels of {@code rawBody}: <b>sub levels first, in wire order, then the
   * parent</b>. Never empty. A body with no sub-transactions projects to exactly one level —
   * itself, {@link TxLevel#feeBearing} {@code true}.
   *
   * @throws RuntimeException if the body cannot be projected — including a hierarchy bean refuses
   *     to fold (see the Dijkstra implementation's refusal of a {@code prototype-2026w35} sub level
   *     that withdraws or carries certificates or governance; from {@code prototype-2026w36} on
   *     those levels are projected and folded). Callers catch this into the same containment/census
   *     path they already use for an undecodable body: a refusal must be loud and counted, never a
   *     silent partial fold.
   */
  List<TxLevel> levelsOf(byte[] rawBody);

  /**
   * Judge one transaction of a <b>Dijkstra</b> block that the Conway decoder refused: does this
   * projection's era decoder read its body and its witness set?
   *
   * <p><b>Why the block-body decoder needs this.</b> A transaction that fails to decode refuses the
   * whole block, as the Haskell node refuses it: a block body is decoded whole, and one part that
   * fails fails the body (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:221-230}: {@code (bodies,
   * bodiesAnn) <- withSlice decCBOR}, {@code (wits, witsAnn) <- withSlice decCBOR}; Dijkstra {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-201}, {@code decodeSeq
   * decodeDijkstraTopTxInBlock}, {@code Dijkstra/Tx.hs:167-173}). {@link ConwayBlockBody} decodes
   * with the Conway decoder, which is not the decoder of a Dijkstra block: it refuses a {@code
   * sub_transactions} body (key 23) and every other Dijkstra novelty that the era admits. So in a
   * Dijkstra block a Conway refusal is not yet a verdict, and {@code ledger-conway} cannot reach
   * the Dijkstra decoder (ADR-0009). This method is that reach.
   *
   * <p><b>Contract.</b> Return normally when the era decoder reads both parts: the transaction is
   * then one bean's Conway-shaped pipeline cannot represent, and the block stands (a hierarchy is
   * folded through {@link #levelsOf}; any other novelty is counted by the fold sites, which keep
   * forging vetoed). Throw when the era decoder refuses either part: the caller refuses the block.
   * <b>Decode only</b>: a transaction this projection reads but will not fold ({@link #levelsOf}'s
   * fail-closed refusals) is not a decode failure and must return normally.
   *
   * <p>The default is the answer of a process with no other era decoder: the Conway refusal stands,
   * so the block is refused. {@link #CONWAY} inherits it. An implementation that claims hierarchies
   * must override it, or every hierarchy in a block is refused.
   *
   * @param rawBody the verbatim {@code transaction_body}
   * @param rawWitnessSet the verbatim {@code transaction_witness_set}
   * @param conwayRefusal what the Conway decoder threw for this transaction
   */
  default void requireEraDecodes(
      byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {
    throw conwayRefusal;
  }

  /**
   * Does the Conway decoder accept {@code rawBody} while the Dijkstra decoder refuses it? True for a
   * certificate of the removed tag 0 or 1. On a Dijkstra block {@link ConwayBlockBody} hands such a
   * body to {@link #requireEraDecodes} as if Conway had refused it, so the block is refused.
   *
   * <p>The default is {@code false}: {@link #CONWAY} and a projection with no other era decoder
   * keep the Conway read. Cheap and total: it never throws.
   */
  default boolean refusedByDijkstraDecoder(byte[] rawBody) {
    return false;
  }

  /**
   * The mempool admission seam paired with this level projection. Defaults to {@link
   * TxAdmissionSeam#CONWAY}; the Dijkstra implementation returns a seam that admits W41 hierarchy,
   * guard, and PlutusV4 transactions.
   */
  default TxAdmissionSeam admissionSeam() {
    return TxAdmissionSeam.CONWAY;
  }

  /**
   * One level of a transaction.
   *
   * @param txId the canonical Blake2b-256 over <b>that level's own original body bytes</b> — for a
   *     sub level the sub body's id, never the parent's (rule 2 above). Always {@code
   *     Blake2b.hash256(rawBody)}, which {@code TxLevelProjectionSeamTest} pins directly.
   * @param rawBody the level's own verbatim body bytes. Carried because the fold sites need them:
   *     {@code StakeDelegationCerts.fromTxBody} reads key 4 off them, and {@code
   *     ConwayTx.rawCollateralReturn} reads key 16. They are also what {@code txId} is the hash of,
   *     which is what makes the identity rule checkable rather than asserted.
   * @param tx the level as a Conway {@link Transaction}, carrying the level's own {@code txId} (the
   *     Dijkstra implementation folds the body's guards in as witness obligations, exactly as
   *     validation judges it). Its {@code fee()} is meaningless on a sub level — use {@code
   *     feeBearing}.
   * @param rawOutputs the verbatim CBOR of each created output, in order, so a served UTxO entry is
   *     byte-identical to a stock node's (never re-encoded from {@code tx.outputs()}).
   * @param feeBearing {@code true} for the parent level only (rule 3 above).
   */
  record TxLevel(
      byte[] txId, byte[] rawBody, Transaction tx, List<byte[]> rawOutputs, boolean feeBearing) {
    public static TxLevel of(Transaction tx) {
      return of(tx, null);
    }

    public static TxLevel of(Transaction tx, byte[] rawBody) {
      return new TxLevel(tx.txId(), rawBody, tx, List.of(), true);
    }

    public Transaction conway() {
      return tx;
    }

    public List<Transaction.Input> inputs() {
      return tx.inputs();
    }

    public List<Transaction.Input> referenceInputs() {
      return tx.referenceInputs();
    }

    public List<Transaction.Input> readInputs() {
      return tx.readInputs();
    }

    public List<Transaction.Output> outputs() {
      return tx.outputs();
    }
  }

  /**
   * The Conway identity: one level, the transaction itself, fee-bearing. {@link #isHierarchy} is
   * always {@code false}, so a fold site holding this projection behaves exactly as it does with no
   * projection at all. The inert default of {@link #active()}.
   */
  TxLevelProjection CONWAY =
      new TxLevelProjection() {
        @Override
        public boolean isHierarchy(byte[] rawBody) {
          return false;
        }

        @Override
        public List<TxLevel> levelsOf(byte[] rawBody) {
          // Decode once: the transaction carries its id (Blake2b-256 of this same body), so no
          // second hash pass is needed.
          Transaction tx = ConwayTx.decodeBody(rawBody);
          return List.of(new TxLevel(tx.txId(), rawBody, tx, ConwayTx.rawOutputs(rawBody), true));
        }

        @Override
        public String toString() {
          return "TxLevelProjection.CONWAY";
        }
      };

  /**
   * The projection this process folds with: the {@linkplain #arm armed} implementation if the boot
   * sequence has run, else {@link #CONWAY}.
   *
   * <p><b>Why a process-wide value rather than a constructor argument at each site.</b> The same
   * reasoning {@link LeiosPrototype} records, and the same lifecycle: which era's level rule a
   * binary folds with is a property of the network it booted onto, not of the individual sink. The
   * UTxO fold alone is reached from six construction sites in three modules ({@code
   * SnapshotUtxoLsm}, {@code ParallelSettledReplay}, {@code MultiForkCandidateLedger}, {@code
   * MultiForkUtxoSink}, {@code SinglePeerValidationWindow}, {@code LedgerHandleTxApplier}), and a
   * site that silently missed the injection would keep the old fold — which for this particular
   * rule means a quietly wrong UTxO rather than a loud refusal. One armed value cannot be missed.
   * Every entry point still takes an explicit-projection overload, so tests and pure callers never
   * touch this.
   */
  static TxLevelProjection active() {
    TxLevelProjection armed = Armed.REF.get();
    return armed == null ? CONWAY : armed;
  }

  /**
   * Arm the projection for this process. Idempotent for the same instance; a conflicting re-arm
   * throws rather than silently re-pointing a running fold at different level semantics.
   */
  static void arm(TxLevelProjection projection) {
    if (projection == null) {
      throw new IllegalArgumentException("the transaction-level projection must not be null");
    }
    TxLevelProjection previous = Armed.REF.compareAndExchange(null, projection);
    if (previous != null && previous != projection) {
      throw new IllegalStateException(
          "the transaction-level projection is already armed as "
              + previous
              + " and cannot be re-armed as "
              + projection
              + " — one process folds one era's levels");
    }
  }

  /**
   * Drop the armed projection. <b>Tests only</b>: production arms exactly once, at boot. Public for
   * the same reason {@link LeiosPrototype#resetForTesting()} is — the dual-mode tests live in
   * consensus, ledger-dijkstra and node-app, none of which share a package with this type.
   */
  static void resetForTesting() {
    Armed.REF.set(null);
    TxAdmissionSeam.resetForTesting();
  }

  /**
   * Holder for the process-wide armed projection. An interface cannot carry private static state,
   * so it lives here; this class is not part of the seam and has no members of its own.
   */
  final class Armed {
    private static final AtomicReference<TxLevelProjection> REF = new AtomicReference<>();

    private Armed() {}
  }
}
