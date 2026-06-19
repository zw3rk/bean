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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;

/**
 * The streaming validate-and-store core of the from-genesis sync (M8-net, stage 1). A batch of
 * era-tagged blocks (as BlockFetch delivers them, in chain order) is:
 *
 * <ol>
 *   <li><b>ledger-validated</b> — UTXOW witnesses + ADA conservation, via the proven {@link
 *       MultiEraReplay} (the 37.5-min from-genesis engine);
 *   <li><b>chain-linked</b> — each block's {@code prev_hash} must equal the previously stored
 *       block's header hash (continuity; a break is counted, never silently accepted);
 *   <li><b>stored</b> — appended to the {@link ImmutableDb} in chain order, keyed by header hash,
 *       so the settled chain is rebuilt from the network and survives a restart.
 * </ol>
 *
 * <p>Block numbers in the store are this builder's own monotonic counter (bean's ImmutableDb format
 * is independent of the network's block numbering — it only requires +1 per append). Consensus
 * (header) enforcement is layered separately (the staking-ledger long pole); this core does the
 * ledger + structural-continuity half.
 *
 * <p><b>Segwit eras only for now</b> (Shelley→Conway, arms 2–7), via {@link EraHeaderPoint}. Byron
 * (arms 0/1) — a different header + tagged hash — is added with its own integration test.
 *
 * <p>Not thread-safe: drive from one sync thread (the {@link MultiEraReplay} fold is sequential).
 */
public final class ChainStore {

  private final MultiEraReplay replay;
  private final ImmutableDb db;

  private long nextBlockNo;
  private byte[] lastHash; // header hash of the last stored block; null when the store is empty
  private long storedBlocks;
  private long chainLinkViolations;

  public ChainStore(MultiEraReplay replay, ImmutableDb db) {
    this.replay = replay;
    this.db = db;
    this.nextBlockNo = db.size(); // resume: continue numbering after whatever is already stored
    this.lastHash = db.tip().map(ImmutableDb.StoredBlock::hash).orElse(null);
  }

  /** One block's chain-point metadata + its verbatim header bytes (for re-serving). */
  private record Meta(long slot, byte[] hash, byte[] prevHash, byte[] header) {}

  /**
   * Validate a batch of era-tagged blocks (in chain order) and append them to the store. The whole
   * batch's witnesses verify in one parallel pass ({@link MultiEraReplay#applyBlocks}); then each
   * block is chain-link-checked and appended.
   */
  public void applyAndStore(List<byte[]> eraTaggedBlocks) {
    // Phase 1 — ledger validation (UTXOW + conservation + UTxO fold) over the whole batch.
    replay.applyBlocks(eraTaggedBlocks);
    // Phase 2 — chain-link + persist, in order.
    for (byte[] block : eraTaggedBlocks) {
      Meta m = decodeMeta(block);
      if (lastHash != null && m.prevHash().length > 0 && !Arrays.equals(m.prevHash(), lastHash)) {
        chainLinkViolations++;
      }
      db.append(nextBlockNo, m.slot(), m.hash(), m.header(), block);
      nextBlockNo++;
      storedBlocks++;
      lastHash = m.hash();
    }
  }

  /** Extract (slot, hash, prevHash, header) from an era-tagged block. Segwit eras only for now. */
  private static Meta decodeMeta(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    int arm = (int) r.readUInt();
    if (arm < 2) {
      throw new IllegalArgumentException(
          "ChainStore does not yet handle Byron arm " + arm + " (added with the Byron brick)");
    }
    r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, header);
    return new Meta(p.slot(), p.headerHash(), p.prevHash(), header);
  }

  /** Blocks appended to the store this run + over its lifetime. */
  public long storedBlocks() {
    return storedBlocks;
  }

  /**
   * Blocks whose {@code prev_hash} did not match the previously stored block (0 on a clean chain).
   */
  public long chainLinkViolations() {
    return chainLinkViolations;
  }

  /** The underlying validating replay — for its witness/conservation counters. */
  public MultiEraReplay replay() {
    return replay;
  }
}
