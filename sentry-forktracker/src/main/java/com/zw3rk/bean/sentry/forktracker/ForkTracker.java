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
package com.zw3rk.bean.sentry.forktracker;

import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Replays the ingest's {@code events.cbor.log} into a <b>per-network</b> {@link BlockDag},
 * surfacing competing tips (chain splits) and observed rollbacks (design §9/§11.6). A shared
 * central store can hold many networks (preview/preprod/mainnet/leios/…); each event's {@code
 * network} tag selects its own DAG so blocks from different networks never share a tree. Each
 * {@link #run} rebuilds the DAGs from the whole feed and atomically rewrites {@code
 * fork_events.jsonl} — idempotent, so the service can poll the growing log.
 */
public final class ForkTracker {

  private final Path eventLog;
  private final Path forkOut;

  public ForkTracker(Path dataDir, Path outDir) {
    try {
      Files.createDirectories(outDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating fork-tracker out dir " + outDir, e);
    }
    this.eventLog = dataDir.resolve("events.cbor.log");
    this.forkOut = outDir.resolve("fork_events.jsonl");
  }

  /**
   * Replay the feed, detect forks/rollbacks, rewrite {@code fork_events.jsonl}; returns the count.
   */
  public int run() {
    Map<String, BlockDag> dags = new HashMap<>(); // one tree per network tag
    List<ForkEvent> events = new ArrayList<>();
    CborEventLog.replay(
        eventLog,
        event -> {
          String network = event.network();
          switch (event.payload()) {
            case SentryPayload.BlockHeaderSeen h ->
                dags.computeIfAbsent(network, BlockDag::new)
                    .addHeader(h.blockHash(), h.prevHash(), h.slotNo(), h.blockNo())
                    .ifPresent(events::add);
            case SentryPayload.ChainRollback r ->
                events.add(
                    ForkEvent.rollbackObserved(
                        network,
                        hex(r.rollbackToHash()),
                        hex(r.previousTipHash()),
                        r.rollbackToSlot(),
                        Math.max(0, r.previousTipSlot() - r.rollbackToSlot())));
            default -> {
              // other event kinds carry no fork signal
            }
          }
        });
    writeAtomic(events);
    return events.size();
  }

  private void writeAtomic(List<ForkEvent> events) {
    StringBuilder sb = new StringBuilder(events.size() * 160);
    for (ForkEvent e : events) {
      sb.append(e.toJson()).append('\n');
    }
    try {
      Path tmp = forkOut.resolveSibling(forkOut.getFileName() + ".tmp");
      Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
      Files.move(tmp, forkOut, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("writing " + forkOut, e);
    }
  }

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }
}
