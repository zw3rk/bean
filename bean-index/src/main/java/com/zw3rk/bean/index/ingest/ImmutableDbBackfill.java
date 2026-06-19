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
package com.zw3rk.bean.index.ingest;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;

/**
 * The fast offline backfill (ADR-0011, Tier&nbsp;0): scan a co-located bean node's settled block
 * store ({@link ImmutableDb} — already offset-indexed on disk) in block order and roll each block
 * forward into the index, far cheaper than re-streaming over the network. The live tip + rollbacks
 * are then followed via chain-sync (the same {@link ChainEvent} pipeline). Block decode is pluggable
 * ({@link BlockDecoder}); {@link #conway()} parses the era-tagged block via {@link BlockView}.
 */
public final class ImmutableDbBackfill {

  private ImmutableDbBackfill() {}

  /** Decode a stored block into an {@link IngestBlock}, or empty to skip it (e.g. non-Conway). */
  @FunctionalInterface
  public interface BlockDecoder {
    Optional<IngestBlock> decode(StoredBlock block);
  }

  /** The Conway decoder: era-tagged block bytes → header point + decoded body. */
  public static BlockDecoder conway() {
    return sb -> {
      BlockView view = BlockView.decode(sb.body());
      if (!view.isConway()) {
        return Optional.empty(); // pre-Conway / unknown era: the index is Conway-only (CLAUDE.md)
      }
      ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
      return Optional.of(new IngestBlock(new IndexPoint(sb.slotNo(), sb.hash()), sb.blockNo(), body));
    };
  }

  /** Backfill every settled block with the default Conway decoder; returns the count applied. */
  public static long run(ImmutableDb db, IndexIngestor ingestor) {
    return run(db, ingestor, conway());
  }

  /** Backfill every settled block in block-number order; returns the count rolled forward. */
  public static long run(ImmutableDb db, IndexIngestor ingestor, BlockDecoder decoder) {
    Optional<StoredBlock> tip = db.tip();
    if (tip.isEmpty()) {
      return 0;
    }
    long tipNo = tip.get().blockNo();
    long firstNo = tipNo - db.size() + 1; // blocks are contiguous (append enforces +1)
    long applied = 0;
    for (long n = firstNo; n <= tipNo; n++) {
      Optional<StoredBlock> sb = db.atNumber(n);
      if (sb.isEmpty()) {
        continue;
      }
      Optional<IngestBlock> block = decoder.decode(sb.get());
      if (block.isPresent()) {
        ingestor.ingest(new ChainEvent.RollForward(block.get()));
        applied++;
      }
    }
    return applied;
  }
}
