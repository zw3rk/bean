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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * A default-off measurement probe of the import fold at every epoch boundary (release item 2: the
 * from-genesis state compared with chain truth). When a batch crosses an epoch boundary, the fold
 * is applied up to the boundary, the fold's UTxO is counted and summed, and one TSV row is appended
 * for the epoch that just ended; then the rest of the batch is applied. The fold sees the same
 * blocks in the same order either way ({@link MultiEraReplay#applyBlocks} is sequential in effect),
 * so the probe changes only the batching of the parallel decode, never the result.
 *
 * <p>Off unless {@code -Dcardano.bean.sync.epochProbe=<file>} names the output file. Columns:
 * {@code epoch, complete, blocks, txs, byron_txs, utxo_count, utxo_lovelace, unix_ms} — the UTxO is
 * the fold's after the last block of {@code epoch}, i.e. at the boundary into {@code epoch + 1}.
 * {@code complete} is 0 for an epoch the run did not see from its first block (a resumed store).
 *
 * <p>Not thread-safe: driven from the store thread, as {@link ChainStore} is.
 */
final class EpochLedgerProbe {

  private static final System.Logger LOG = System.getLogger(EpochLedgerProbe.class.getName());

  /** The JVM property that names the output file and so turns the probe on. */
  static final String PROPERTY = "cardano.bean.sync.epochProbe";

  private static final String HEADER =
      "epoch\tcomplete\tblocks\ttxs\tbyron_txs\tutxo_count\tutxo_lovelace\tunix_ms\n";

  private final Path out; // null: off
  private final EpochSchedule schedule;
  private long epoch = -1; // the epoch of the last applied block; -1 before the first
  private boolean complete; // the current epoch was seen from its first block
  private long blocks;
  private long txsAtStart;
  private long byronTxsAtStart;

  EpochLedgerProbe(Path out, EpochSchedule schedule) {
    this.out = out;
    this.schedule = schedule;
  }

  /** The probe the JVM property asks for, on the given network's epoch schedule. */
  static EpochLedgerProbe fromProperty() {
    String file = System.getProperty(PROPERTY);
    if (file == null || file.isBlank()) {
      return new EpochLedgerProbe(null, null);
    }
    // The ChainStore does not know the network magic: name it with <PROPERTY>.magic (default
    // mainnet), which selects the epoch schedule.
    long magic = Long.getLong(PROPERTY + ".magic", 764824073L);
    return new EpochLedgerProbe(Path.of(file), EpochSchedule.forMagic(magic));
  }

  boolean enabled() {
    return out != null;
  }

  /**
   * Apply {@code blocks} (with their {@code metas}, same order) to {@code replay}, writing one row
   * per epoch boundary the batch crosses. Off: one {@link MultiEraReplay#applyBlocks} call.
   */
  void apply(MultiEraReplay replay, List<byte[]> blocksIn, List<ChainStore.Meta> metas) {
    if (out == null) {
      replay.applyBlocks(blocksIn);
      return;
    }
    int from = 0;
    for (int i = 0; i < metas.size(); i++) {
      long e = epochOf(metas.get(i));
      if (epoch < 0) {
        start(replay, e, isEpochStart(metas.get(i), e));
      } else if (e > epoch) {
        if (i > from) {
          replay.applyBlocks(blocksIn.subList(from, i));
          from = i;
        }
        // The state the next epoch starts from: the era translation at this boundary first.
        replay.enterArm(metas.get(i).arm());
        writeRow(replay);
        start(replay, e, true);
      }
      blocks++;
    }
    if (from < blocksIn.size()) {
      replay.applyBlocks(blocksIn.subList(from, blocksIn.size()));
    }
  }

  private void start(MultiEraReplay replay, long e, boolean fromFirstBlock) {
    epoch = e;
    complete = fromFirstBlock;
    blocks = 0;
    txsAtStart = replay.txApplied();
    byronTxsAtStart = replay.byronTxApplied();
  }

  /** Whether a block is the first one of its epoch the run can know of. */
  private boolean isEpochStart(ChainStore.Meta m, long e) {
    // A run that starts at the chain's first block sees epoch 0 from its start; a resumed store
    // starts mid-epoch unless its first new block happens to open one, which it cannot tell.
    return e == 0 && m.slot() == 0;
  }

  private long epochOf(ChainStore.Meta m) {
    return m.byronEpoch() >= 0 ? m.byronEpoch() : schedule.epochOf(m.slot());
  }

  private void writeRow(MultiEraReplay replay) {
    long[] stats = replay.utxoCountAndLovelace();
    String row =
        epoch
            + "\t"
            + (complete ? 1 : 0)
            + "\t"
            + blocks
            + "\t"
            + (replay.txApplied() - txsAtStart)
            + "\t"
            + (replay.byronTxApplied() - byronTxsAtStart)
            + "\t"
            + stats[0]
            + "\t"
            + stats[1]
            + "\t"
            + System.currentTimeMillis()
            + "\n";
    try {
      if (!Files.exists(out)) {
        Files.writeString(out, HEADER, StandardCharsets.UTF_8, StandardOpenOption.CREATE);
      }
      Files.writeString(out, row, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("the epoch probe could not write " + out, e);
    }
    LOG.log(System.Logger.Level.INFO, "[epoch-probe] " + row.strip());
  }
}
