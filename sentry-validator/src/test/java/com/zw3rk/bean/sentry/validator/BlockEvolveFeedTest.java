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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The block-evolve feed (#16): applying captured blocks advances the live UTxO + tip, with
 * halt-on-unavailable (order preserved) and multi-sensor dedup.
 */
final class BlockEvolveFeedTest {

  private static final ProtocolParams PP = new ProtocolParams(44, 155_381);

  private static byte[] block() throws IOException {
    try (var in =
        BlockEvolveFeedTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  private static SentryEvent blockBody(String network, int tag, String rawKey) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) tag);
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "e" + tag,
        "s",
        "b",
        tag,
        1L,
        1L,
        0L,
        "c",
        "hmac",
        "k",
        network,
        2L,
        "global-dedup",
        "v",
        new SentryPayload.BlockBodySeen(
            h, h, 100 + tag, 10 + tag, 0, rawKey, SentryPayload.VerifyStatus.OK));
  }

  private static void writeLog(Path data, SentryEvent... events) throws IOException {
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      for (SentryEvent e : events) {
        CborEventLog.append(ch, SentryEventCodec.encode(e));
      }
    }
  }

  private static LiveLedgerState empty(Path dir) throws IOException {
    return new LiveLedgerState(
        LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY), PP, new byte[] {1}, null);
  }

  @Test
  void appliesACapturedBlockAndAdvancesTheTip(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] raw = block();
    long slot = BlockView.decode(raw).header().slot();
    writeLog(data, blockBody("preview", 1, "raw/preview/block/aa"));
    Map<String, byte[]> r2 = Map.of("preview/block/aa", raw);

    try (LiveLedgerState state = empty(tmp.resolve("utxo"))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(1, feed.evolveOnce());
      assertEquals(1, feed.appliedCount());
      assertEquals(slot, state.tip().orElseThrow().slot(), "the tip advances to the applied block");
    }
  }

  @Test
  void haltsAtAnUnavailableBodyThenResumes(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    writeLog(data, blockBody("preview", 1, "raw/preview/block/aa"));
    Map<String, byte[]> r2 = new HashMap<>(); // body absent at first

    try (LiveLedgerState state = empty(tmp.resolve("utxo"))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(0, feed.evolveOnce(), "halt while the body is unavailable");
      r2.put("preview/block/aa", block());
      assertEquals(1, feed.evolveOnce(), "resume once it lands in R2");
    }
  }

  @Test
  void dedupsTheSameBlockSeenByManySensors(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    writeLog(
        data,
        blockBody("preview", 1, "raw/preview/block/aa"),
        blockBody("preview", 2, "raw/preview/block/aa"),
        blockBody("preview", 3, "raw/preview/block/aa"));
    Map<String, byte[]> r2 = Map.of("preview/block/aa", block());

    try (LiveLedgerState state = empty(tmp.resolve("utxo"))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(1, feed.evolveOnce(), "the block is applied once across all three sensors");
    }
  }

  @Test
  void ignoresOtherNetworks(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    writeLog(data, blockBody("mainnet", 1, "raw/mainnet/block/aa"));
    Map<String, byte[]> r2 = Map.of("mainnet/block/aa", block());

    try (LiveLedgerState state = empty(tmp.resolve("utxo"))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(0, feed.evolveOnce(), "a preview feed ignores mainnet blocks");
      assertTrue(state.tip().isEmpty());
    }
  }
}
