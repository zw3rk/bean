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

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Maintains the persisted {@link PraosNonceCheckpoint} at the chain store's <b>settled</b> tip —
 * the write side of the #78 fix. It folds the settled (immutable, never-rolled-back) header chain
 * forward from its seed point exactly as {@link PeerHeaderValidator#fastForwardThrough} does — in
 * fact it reuses a {@code PeerHeaderValidator} as the fold engine, so the evolved η is
 * byte-identical to what the per-peer follow validators compute — and after each advance writes the
 * settled tip's {@link PraosNonces}/epoch/op-cert-counter state to disk. On a later resume the
 * per-peer validators seed from that checkpoint instead of re-deriving η from the snapshot over a
 * possibly-gapped chain (which VRF-false-rejects the canonical tip and wedges the follow — the
 * production outage).
 *
 * <p><b>Contiguity guard.</b> The fold starts at the seed point's successor and each block must
 * chain to the previous (its prev-hash == the running cursor hash). If the store's earliest settled
 * block does <em>not</em> descend from the seed point (a stale db vs a swapped-in older snapshot,
 * or a multi-epoch gap), the checkpointer refuses to fold a wrong η and writes <em>no</em>
 * checkpoint — so the resume-time {@link MultiPeerFollower} seed-gap guard fails loud instead of
 * the follow silently wedging on a bogus η.
 *
 * <p>Not thread-safe: {@link #advance} is called from a single background task. It only ever reads
 * the settled store and folds forward, so it never contends with the volatile fork choice.
 */
final class SettledNonceCheckpointer {

  private static final HexFormat HEX = HexFormat.of();

  /** No-op crypto: {@code fastForwardThrough} never validates, so the fold needs no real crypto. */
  private static final PeerHeaderValidator.HeaderCrypto NO_CRYPTO =
      (rawHeader, epochNonce, sigma, checkLeadership) -> true;

  private final PeerHeaderValidator folder;
  private final Path checkpointFile;

  // The cursor: the last point folded through. Initially the seed point (which may be the unstored
  // snapshot base); after the first advance it is always a stored settled block.
  private byte[] cursorHash;
  private long cursorSlot;
  private long cursorBlockNo; // Long.MIN_VALUE until the first stored block is folded
  private boolean gapReported;

  /**
   * @param seedNonces the Praos nonce state at {@code seedPointHash} (snapshot, or a loaded prior
   *     checkpoint)
   * @param seedEpoch the epoch in force at the seed point
   * @param seedOcert the per-issuer op-cert counters in force at the seed point
   * @param seedPointHash the seed point's block hash (the snapshot base — unstored — or a
   *     checkpoint tip)
   * @param seedBlockNo the seed point's block number, or {@code Long.MIN_VALUE} for the unstored
   *     snapshot base (so the first settled block, at any number, is folded)
   * @param epochs the network epoch schedule
   * @param stabilityWindow the randomness-stabilisation window (slots)
   * @param checkpointFile where the checkpoint sidecar is written
   */
  SettledNonceCheckpointer(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      byte[] seedPointHash,
      long seedBlockNo,
      EpochSchedule epochs,
      long stabilityWindow,
      Path checkpointFile) {
    this.folder =
        new PeerHeaderValidator(
            seedNonces,
            seedEpoch,
            seedOcert,
            Long.MIN_VALUE, // no snapshot-epoch static-stake leadership — fold never calls crypto
            Map.of(),
            epochs,
            stabilityWindow,
            NO_CRYPTO,
            1);
    this.checkpointFile = checkpointFile;
    this.cursorHash = seedPointHash.clone();
    this.cursorSlot =
        seedEpoch; // overwritten on the first fold; only cursorHash matters until then
    this.cursorBlockNo = seedBlockNo;
  }

  /**
   * Fold any newly-settled blocks (from the cursor to the store's settled tip) into the running
   * Praos state and, if it advanced, rewrite the checkpoint at the new settled tip. Cheap and
   * idempotent: a no-op when nothing settled since the last call. Best-effort — any failure is
   * swallowed (a missing checkpoint only costs the fast-resume, never correctness: the resume falls
   * back to the snapshot seed under the seed-gap guard).
   */
  void advance(ChainDb chainDb) {
    try {
      Optional<StoredBlock> settled = chainDb.settledTip();
      if (settled.isEmpty()) {
        return; // nothing settled yet
      }
      long settledNo = settled.get().blockNo();
      if (cursorBlockNo != Long.MIN_VALUE && settledNo <= cursorBlockNo) {
        return; // already checkpointed at or past the settled tip
      }
      // Where the walk starts: the successor of the cursor. When the cursor is the unstored
      // snapshot
      // base, get(cursorHash) is empty and we start at the store's earliest retained block,
      // guarding
      // that it descends from the seed (else a gap — see class doc).
      boolean cursorStored = chainDb.get(cursorHash).isPresent();
      Optional<StoredBlock> cur = cursorStored ? chainDb.next(cursorHash) : chainDb.next(null);
      boolean advanced = false;
      while (cur.isPresent() && cur.get().blockNo() <= settledNo) {
        StoredBlock b = cur.get();
        BlockHeader h = BlockHeader.decode(b.header());
        // Contiguity: every folded block must chain from the cursor. A mismatch at the very first
        // block off the seed is the seed gap (stale db vs snapshot) — refuse and write nothing.
        if (!Arrays.equals(h.prevHash(), cursorHash)) {
          if (!gapReported) {
            System.err.printf(
                "[nonce-checkpoint] #78 SEED GAP: settled block %s (slot %d) does not descend from"
                    + " the seed point %s — not writing a checkpoint (a stale db vs snapshot).%n",
                HEX.formatHex(b.hash()), b.slotNo(), HEX.formatHex(cursorHash));
            gapReported = true;
          }
          break;
        }
        if (h.isConway()) {
          folder.fastForwardThrough(List.of(h));
        }
        cursorHash = b.hash();
        cursorSlot = b.slotNo();
        cursorBlockNo = b.blockNo();
        advanced = true;
        cur = chainDb.next(b.hash());
      }
      if (advanced) {
        new PraosNonceCheckpoint(
                cursorSlot,
                cursorHash,
                folder.currentEpoch(),
                folder.praosNonces(),
                folder.opcertCountersSnapshot())
            .writeTo(checkpointFile);
      }
    } catch (RuntimeException best) {
      // Best-effort: a checkpoint is an optimisation, never a correctness dependency.
      System.err.println("[nonce-checkpoint] advance skipped: " + best);
    }
  }

  /** The settled point the checkpoint currently covers, or empty before the first fold. */
  Optional<Long> checkpointedSlot() {
    return cursorBlockNo == Long.MIN_VALUE ? Optional.empty() : Optional.of(cursorSlot);
  }
}
