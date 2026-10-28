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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.List;
import java.util.Optional;

/**
 * A sink a node follower feeds each followed block (and rollback) into, so a stateful consumer —
 * such as the live UTxO — can keep current with the chain. Decoupled from the follow loop so the
 * loop stays generic (M1's "persist only" mode passes {@code null}).
 */
public interface BlockSink {

  /** Apply a block rolled forward at {@code point} (the raw Conway block CBOR fetched by point). */
  void applyBlock(LedgerPoint point, byte[] rawBlock);

  /**
   * Apply a rolled-forward ranking block together with the transaction bodies of the Endorser
   * Block(s) it anchors (Linear Leios), so an EB-carried spend is folded into the sink's state. The
   * default ignores the EB txs (RB-only — backward-compatible) — the UTxO sinks ({@code
   * SnapshotUtxoLsm}, {@code MultiForkUtxoSink}) override it. Without this the producer's UTxO is
   * incomplete on a Leios net and forges double-spends (the {@code from-genesis-utxo-eb-gap}
   * defect). See B3.4b in lode/plan/leios-block-adoption-milestone.md.
   */
  default void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    applyBlock(point, rawBlock);
  }

  /**
   * Apply a certifying ranking block together with the transaction closure of the Endorser Block a
   * <b>network quorum has certified</b> — the "the certificate wins" fold ({@code
   * EbFoldingBlockSink#foldOnCertificate}). Byte-for-byte the same fold as {@link
   * #applyBlock(LedgerPoint, byte[], List)}; what differs is the AUTHORITY it carries.
   *
   * <p>A sink on this path must not let one of its own <b>local verdicts</b> refuse the block. The
   * whole premise of the fix is that a private rule at this seam does not make bean a stricter
   * validator, it makes it a different ledger protocol — the reasoning that stopped Gate B's
   * rejection from dropping a certified closure applies identically to any other fail-closed switch
   * the fold owns. Concretely: with {@code -Dcardano.bean.sigma.fold.enforce} on, {@link
   * LedgerStateTracker} rethrows a per-transaction fold failure so the frame rolls back and the
   * follow rewinds. On a certified closure that is a wedge, not a safeguard — the UTxO sink skips
   * the entry, the σ sink refuses the block, the follower is re-presented the same CertRB and
   * crash/reconnect loops for ever. So the tracker overrides this to fold in MONITOR whatever the
   * posture: the σ hole is counted in the census and the block still commits.
   *
   * <p>The default is the plain 3-arg apply, which is exactly right for a sink with no local
   * verdict to suppress (every UTxO sink, the governance/mempool sinks). A <b>decorator</b> that
   * forwards {@link #applyBlock(LedgerPoint, byte[], List)} must forward this too, or the authority
   * is silently downgraded to a local one at the wrapper.
   */
  default void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    applyBlock(point, rawBlock, certifiedClosure);
  }

  /**
   * Apply a block whose <b>pure per-block decode was precomputed off the fold thread</b> — the
   * fast-restart parallel-replay seam (fast-restart RCA part 3). The default re-decodes from {@link
   * PreDecodedBlock#rawBlock()} via {@link #applyBlock}, so a sink that does not override this is
   * <b>correct with no change</b> (it just pays the decode on the fold thread, unaccelerated). The
   * heavy folds — the UTxO sinks ({@code SnapshotUtxoLsm}, {@code MultiForkUtxoSink}) and the σ
   * tracker ({@code LedgerStateTracker}) — override it to consume the precomputed {@code view} /
   * {@code body} / {@code utxoDiff} instead of re-decoding, funnelling into the <em>same</em>
   * internal apply as {@link #applyBlock} so the folded state is byte-identical. A {@code !decoded}
   * carrier falls straight back to {@link #applyBlock} (reproducing the serial error handling); a
   * {@code decoded} carrier with a {@code null} body/diff is a genuine era no-op.
   *
   * <p>Called only on the boot-time replay thread, before the network follow starts — no concurrent
   * writer touches the sink — and always in chain order, so overriding sinks keep their existing
   * per-point idempotency + fold cadence exactly as {@link #applyBlock} does.
   */
  default void applyDecoded(PreDecodedBlock pre) {
    applyBlock(pre.point(), pre.rawBlock(), pre.endorserBlockTxBodies());
  }

  /** Undo blocks above {@code point} on a chain rollback (reorg). */
  void rollbackTo(LedgerPoint point);

  /**
   * Open a reorg-apply batch (adopt-throughput fix A,
   * lode/plan/leios-adopt-throughput-under-load.md). The reorg coordinator brackets its per-block
   * {@link #applyBlock} loop with {@code beginReorgBatch()} … {@link #endReorgBatch()} so a sink
   * whose per-block work is redundant within one adopted chunk can defer it to a single chunk-end
   * pass. The default is a no-op — a sink that does not override this keeps its exact per-block
   * behaviour; only the mempool-pruning sink defers (it accumulates the confirmed tx ids across the
   * chunk and prunes/revalidates the whole mempool <em>once</em> at {@code endReorgBatch}, against
   * the fully-folded live UTxO, instead of once per block — turning {@code O(blocks × mempool)}
   * into {@code O(chunks × mempool)}). Applying a block <em>outside</em> a batch (settled replay,
   * single direct {@code applyBlock}) still prunes per-block, so the deferral can never leak an
   * unflushed accumulation.
   */
  default void beginReorgBatch() {}

  /**
   * Close the batch opened by {@link #beginReorgBatch()} and flush any deferred work. Called by the
   * reorg coordinator after its per-block apply loop; on the apply-failure path the sink has
   * already been rolled back (clearing the accumulation) so this flushes nothing. Idempotent and
   * safe to call with no batch open or an empty accumulation. Default no-op.
   */
  default void endReorgBatch() {}

  /**
   * A scope an adoption (reorg) holds around its WHOLE sequence, from before the chain-store switch
   * to after {@link #endReorgBatch()}. Closing never throws a checked exception.
   */
  interface AdoptionScope extends AutoCloseable {
    /** The scope of a sink with nothing to serialise or publish. */
    AdoptionScope NONE = () -> {};

    @Override
    void close();
  }

  /**
   * Open the adoption scope (E21). The reorg coordinator opens it before it touches the chain store
   * and closes it, in a {@code finally}, after the batch is closed, so that
   *
   * <ul>
   *   <li>the one adoption <b>ordering lock</b> ({@code AdoptionSinkCoordinator}) is held across
   *       the heal, the sink rollback, every branch apply and the batch close, and a local
   *       self-adopt can never slip between two of those steps; and
   *   <li>the mempool sink publishes <b>reorg-in-flight</b> for the whole adoption (not only from
   *       {@link #beginReorgBatch()}), so the forge's empty-body escape stays closed until the
   *       adoption has finished.
   * </ul>
   *
   * Lock order is: reorg coordinator monitor, then this ordering scope, then the chain-store
   * monitor. Never take the store monitor and then open this scope. A decorator must forward this
   * call to its delegate, or the scope silently stops at the wrapper. The default is a no-op.
   */
  default AdoptionScope adoptionScope() {
    return AdoptionScope.NONE;
  }

  /**
   * The chain point this sink has applied up to — its <b>live</b> in-memory position, advancing on
   * every {@link #applyBlock}. The follow loop uses it as the authoritative resume point so a
   * reconnect never restarts <em>ahead</em> of the applied UTxO (which would silently gap the view
   * the node serves) — and, equally, resumes <em>forward</em> from where the sink actually is
   * rather than rewinding to the startup snapshot. Empty for a stateless sink that imposes no
   * resume constraint; the UTxO overlay ({@code SnapshotUtxo}) overrides it. Default empty.
   */
  default Optional<LedgerPoint> appliedPoint() {
    return Optional.empty();
  }

  /**
   * Rewind this sink's applied point back to {@code resumePoint} so a re-followed window is
   * actually re-applied rather than silently skipped (#74). The follow loop calls this on resume
   * <b>only</b> when the sink's applied point is ahead of the durable chain-store tip — the
   * cross-restart invariant violation where the overlay checkpoint raced ahead while the chain
   * store's volatile (&lt;k) blocks were lost. Implementations must move the point only
   * <em>backward</em> (never forward) and must keep re-application idempotent. Returns {@code true}
   * if a rewind happened (so the loop can log that a gapped view was healed); the default no-op
   * sink returns {@code false}.
   */
  default boolean realignTo(LedgerPoint resumePoint) {
    return false;
  }
}
