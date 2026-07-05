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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Block-evolve feed along the winning chain (#19): the canonical chain (built from captured
 * headers, bodies fetched by the header→body join) advances the UTxO + tip; an unavailable body
 * halts the pass; a reorg to a longer competing branch rolls back and re-applies (not stacks);
 * other networks are ignored.
 */
final class BlockEvolveFeedTest {

  private static final ProtocolParams PP = new ProtocolParams(44, 155_381);
  private static int seq = 0;

  private static byte[] block() throws IOException {
    try (var in =
        BlockEvolveFeedTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static SentryEvent event(String network, SentryPayload payload) {
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "e" + (seq++),
        "s",
        "b",
        seq,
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
        payload);
  }

  private static SentryEvent header(String net, byte[] hash, byte[] prev, long slot, long blockNo) {
    return event(
        net, new SentryPayload.BlockHeaderSeen(hash, prev, slot, blockNo, filled(0), filled(0), 0L, 0, 0));
  }

  private static SentryEvent body(String net, byte[] hash, String key, long slot, long blockNo) {
    return event(
        net,
        new SentryPayload.BlockBodySeen(
            hash, filled(0), slot, blockNo, 1, key, SentryPayload.VerifyStatus.OK));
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

  private static LiveLedgerState state(Path dir, LedgerPoint base) throws IOException {
    return new LiveLedgerState(
        LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY), PP, new byte[] {1}, base);
  }

  @Test
  void appliesTheWinningChainAndAdvancesTheTip(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] raw = block();
    byte[] hx = BlockView.decode(raw).headerHash();
    long slot = BlockView.decode(raw).header().slot();
    long blockNo = BlockView.decode(raw).header().blockNo();
    String key = "raw/preview/block/" + HexFormat.of().formatHex(hx);
    writeLog(
        data,
        header("preview", hx, filled(0xAA), slot, blockNo),
        body("preview", hx, key, slot, blockNo));
    Map<String, byte[]> r2 = Map.of("preview/block/" + HexFormat.of().formatHex(hx), raw);

    try (LiveLedgerState state = state(tmp.resolve("utxo"), new LedgerPoint(1, filled(0)))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(1, feed.evolveOnce());
      assertEquals(1, feed.appliedCount());
      assertEquals(slot, state.tip().orElseThrow().slot(), "the tip advances to the winning block");
    }
  }

  @Test
  void haltsWhenBodyNotInR2ThenResumes(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] raw = block();
    byte[] hx = BlockView.decode(raw).headerHash();
    long slot = BlockView.decode(raw).header().slot();
    long blockNo = BlockView.decode(raw).header().blockNo();
    String suffix = "preview/block/" + HexFormat.of().formatHex(hx);
    writeLog(
        data,
        header("preview", hx, filled(0xAA), slot, blockNo),
        body("preview", hx, "raw/" + suffix, slot, blockNo));

    Map<String, byte[]> r2 = new HashMap<>(); // body absent at first
    try (LiveLedgerState state = state(tmp.resolve("utxo"), new LedgerPoint(1, filled(0)))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(0, feed.evolveOnce(), "halt while the body is unavailable");
      r2.put(suffix, raw);
      assertEquals(1, feed.evolveOnce(), "resume once it lands in R2");
    }
  }

  @Test
  void malformedRawObjectKeyDoesNotFetch(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] raw = block();
    byte[] hx = BlockView.decode(raw).headerHash();
    long slot = BlockView.decode(raw).header().slot();
    long blockNo = BlockView.decode(raw).header().blockNo();
    writeLog(
        data,
        header("preview", hx, filled(0xAA), slot, blockNo),
        body("preview", hx, "raw/preview/block/abcd", slot, blockNo));
    List<String> fetched = new ArrayList<>();

    try (LiveLedgerState state = state(tmp.resolve("utxo"), new LedgerPoint(1, filled(0)))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(
              data,
              s -> {
                fetched.add(s);
                return Optional.empty();
              },
              state,
              "preview");

      assertEquals(1, feed.evolveOnce(), "malformed key is permanently skipped");
      assertEquals(1, feed.appliedCount());
      assertTrue(fetched.isEmpty(), "malformed key must not reach the coordinator fetcher");
      assertEquals(1, state.tip().orElseThrow().slot(), "tip stays at base");
    }
  }

  @Test
  void reorgToALongerBranchRollsBackAndReapplies(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] raw = block();
    // Block X (block_no 10) — applied first; then a competing block Y (block_no 20) off a different
    // root becomes the winning chain, so X is no longer canonical → rollback + apply Y (not stack).
    byte[] hx = filled(0x11);
    byte[] hy = filled(0x22);
    String keyX = "raw/preview/block/" + HexFormat.of().formatHex(hx);
    String keyY = "raw/preview/block/" + HexFormat.of().formatHex(hy);
    writeLog(
        data, header("preview", hx, filled(0xAA), 100, 10), body("preview", hx, keyX, 100, 10));
    Map<String, byte[]> r2 = new HashMap<>();
    r2.put("preview/block/" + HexFormat.of().formatHex(hx), raw);
    r2.put("preview/block/" + HexFormat.of().formatHex(hy), raw); // same body bytes; distinct point

    try (LiveLedgerState state = state(tmp.resolve("utxo"), new LedgerPoint(1, filled(0)))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(1, feed.evolveOnce(), "X applied");
      assertEquals(100, state.tip().orElseThrow().slot());

      // Y (block_no 20) appears on a competing branch → the new winning chain is [Y], not [X].
      writeLog(
          data, header("preview", hy, filled(0xBB), 200, 20), body("preview", hy, keyY, 200, 20));
      assertEquals(1, feed.evolveOnce(), "reorg: X rolled back, Y applied");
      assertEquals(1, feed.appliedCount(), "the applied chain is [Y], not [X, Y]");
      assertEquals(200, state.tip().orElseThrow().slot(), "tip is now Y");
    }
  }

  @Test
  void ignoresOtherNetworks(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] raw = block();
    byte[] hx = BlockView.decode(raw).headerHash();
    String key = "raw/mainnet/block/" + HexFormat.of().formatHex(hx);
    writeLog(data, header("mainnet", hx, filled(0xAA), 100, 10), body("mainnet", hx, key, 100, 10));
    Map<String, byte[]> r2 = Map.of("mainnet/block/" + HexFormat.of().formatHex(hx), raw);

    try (LiveLedgerState state = state(tmp.resolve("utxo"), new LedgerPoint(1, filled(0)))) {
      BlockEvolveFeed feed =
          new BlockEvolveFeed(data, s -> Optional.ofNullable(r2.get(s)), state, "preview");
      assertEquals(0, feed.evolveOnce(), "a preview feed ignores mainnet blocks");
      assertTrue(state.tip().orElseThrow().slot() == 1, "tip stays at base");
    }
  }
}
