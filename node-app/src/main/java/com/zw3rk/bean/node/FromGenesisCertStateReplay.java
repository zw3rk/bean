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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;

/**
 * Boot-time rebuild of the from-genesis cert / stake / pool state (#117).
 *
 * <p>On a from-genesis node (no Mithril snapshot) {@code FullNodeMain.buildLedgerStateTracker}
 * seeds the {@link LedgerStateTracker} at GENESIS — epoch 0, only the bootstrap pool. But the
 * node's UTxO overlay is <b>durable</b>, so the live follow does not restart from genesis: it
 * RESUMES FROM THE TIP. The tracker is a follow {@link BlockSink}, so it then only ever sees blocks
 * from the resume point forward and <b>never folds the historical pool-registration /
 * stake-delegation certificates</b> (a pool registered tens of thousands of blocks back, e.g.
 * magic-164 epoch 21). The symptom: every pool reads {@code registered=false} / σ=0 in σ-watch
 * ({@code ProducerWiring}), so a from-genesis producer is never VRF-elected and cannot register
 * pools / compute σ live.
 *
 * <p>This driver closes the gap. Before the live follow starts, it replays the local durable chain
 * — the {@link ChainDb}, spanning the settled {@code ImmutableDb} + the volatile fragment — in
 * chain order from the oldest block we hold up to the tip, folding each block through {@link
 * LedgerStateTracker#applyBlock}. It is:
 *
 * <ul>
 *   <li><b>fold-only</b> — the blocks are already settled / trusted in the local store, so there is
 *       no re-validation (no witness / phase-1 / header checks): just the stake / cert fold;
 *   <li><b>CertState-only</b> — it does NOT touch the persisted UTxO overlay (which is already
 *       correct — the resume reconciliation in {@code FullNodeMain} handles it);
 *   <li><b>idempotent per point</b> — {@code applyBlock} skips any block at or before the tracker's
 *       current point, so the live follow re-applying the resume tail does no double-fold.
 * </ul>
 *
 * <p>A true cold from-genesis boot (an empty store) folds nothing and the live follow builds the
 * state forward from origin, exactly as before.
 *
 * <p>The fold path is the production {@code applyBlock} (so Dijkstra arm-8 blocks fold via {@code
 * isParsed}); memory stays bounded because the tracker's rollback journal is capped at {@code k}
 * blocks ({@code LedgerState#enableJournal}), so a {@code ~10^5}-block replay retains only the last
 * {@code k} undo frames, not all of them.
 *
 * <p><b>#167 KNOWN RESIDUE — Endorser-Block certs are NOT replayed on boot.</b> This replay reads
 * only the ranking-block bytes from the {@link ChainDb} ({@code StoredBlock#body}) and folds them
 * through the 2-arg {@code applyBlock}. On a Linear Leios net a stake / pool / delegation cert that
 * landed in an <em>Endorser Block</em> (not the RB) is therefore NOT rebuilt here — the live follow's
 * 3-arg EB fold (#167, {@code EbFoldingBlockSink} over the tracker) applies it, but that path is not
 * available to the boot replay: the EB tx bodies are retained only in memory (the live
 * {@code LeiosProducerService#ebTxsBySlot} / {@code LeiosRelayStore#ebTxs} maps), keyed by slot, and
 * are <b>not persisted across a restart</b> — the ChainDb stores the RB (whose Leios cert segments
 * hold no txs), never the fetched EB payloads. So on a from-genesis restart an EB-carried cert is
 * lost until the live follow re-observes it (or the pool re-registers/re-delegates in a later RB).
 * A real fix requires persisting the fetched EB tx bodies alongside the chain (a larger M8.x item,
 * the same EB-retention gap the UTxO boot-resume has); until then this is a documented residue, not
 * a fold this driver can perform. Preview/Preprod (Conway, non-Leios) are unaffected — no EBs.
 */
public final class FromGenesisCertStateReplay {

  /**
   * Emit a progress line every this many folded blocks (a long replay is ~10^5 Dijkstra blocks).
   */
  private static final long PROGRESS_EVERY = 20_000L;

  private FromGenesisCertStateReplay() {}

  /**
   * Fold every locally-stored block (oldest → tip) through {@code tracker}, rebuilding the cert /
   * stake / pool state the resuming follow would otherwise miss. Returns the number of blocks
   * folded (0 when the store is empty — a cold from-genesis boot).
   *
   * <p>Iterates by block number across the settled + volatile stores ({@link ChainDb#atNumber}),
   * one read per block. A pure read of the chain store; the live follow has not started, so no
   * concurrent writer touches the tracker.
   */
  public static long rebuild(ChainDb chainDb, LedgerStateTracker tracker) {
    long total = chainDb.size();
    if (total == 0) {
      return 0L; // cold from-genesis boot: nothing to replay; the live follow builds forward
    }
    System.out.printf(
        "↻ from-genesis: rebuilding CertState from the local chain (%d block(s) → tracker)…%n",
        total);
    long folded = 0L;
    // next(null) yields the oldest block we hold (settled store first, else the volatile fragment);
    // then walk forward by contiguous block number.
    Optional<StoredBlock> cursor = chainDb.next(null);
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      // b.body() is the bare cardanoBlock arm — the same bytes the follow feeds applyBlock, which
      // decodes it, skips eras it does not parse (isParsed), and folds Conway + Dijkstra blocks.
      // RB-only by construction: the ChainDb holds no EB tx bodies to fold here (see the #167
      // KNOWN RESIDUE in the class doc), so this stays the 2-arg apply.
      tracker.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      folded++;
      if (folded % PROGRESS_EVERY == 0) {
        System.out.printf(
            "↻ from-genesis: rebuilding CertState from the local chain: %d/%d block(s)…%n",
            folded, total);
      }
      cursor = chainDb.atNumber(b.blockNo() + 1);
    }
    System.out.printf(
        "✓ from-genesis: CertState rebuilt from %d local block(s) — the follow now resumes from the"
            + " tip with pools/σ reflecting full history%n",
        folded);
    return folded;
  }
}
