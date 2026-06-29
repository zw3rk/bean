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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Captured-tx ingestion (#87): replay {@code tx_body_seen} events, fetch the standalone tx body
 * from the coordinator, decode it, and hand it to the sink — with multi-sensor dedup,
 * skip-on-unavailable, present-but-undecodable marking, and processed-set persistence across
 * restarts. Drives the feed with a standalone tx reassembled from a real captured Conway block.
 */
final class CapturedTxFeedTest {

  /**
   * A standalone tx ({@code [body, wits, valid, aux]}) reassembled from a real block's first tx.
   */
  private static byte[] standaloneTx() throws IOException {
    byte[] raw;
    try (var in =
        CapturedTxFeedTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      raw = in.readAllBytes();
    }
    ConwayBlockBody body = ConwayBlockBody.decode(BlockView.decode(raw).bodySegments());
    ConwayBlockBody.BlockTransaction bt = body.transactions().get(0);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4).writeEncoded(bt.bodyBytes()).writeEncoded(bt.witnessBytes());
    w.writeBool(bt.valid());
    if (bt.auxBytes() == null) {
      w.writeNull();
    } else {
      w.writeEncoded(bt.auxBytes());
    }
    return w.toByteArray();
  }

  private static String txIdOf(byte[] standaloneTx) {
    return HexFormat.of()
        .formatHex(ConwayTx.txId(ConwayTx.decodeTransaction(standaloneTx).rawBody()));
  }

  private static SentryEvent txEvent(String network, String txIdHex, String rawObjectKey, int seq) {
    byte[] txId = HexFormat.of().parseHex(txIdHex);
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "e" + seq,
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
        new SentryPayload.TxBodySeen(
            txId, new byte[32], txId.length, SentryPayload.VerifyStatus.OK, rawObjectKey, "ok"));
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

  @Test
  void decodesAndYieldsACapturedTx(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] tx = standaloneTx();
    String txId = txIdOf(tx);
    String key = "raw/preview/tx/" + txId;
    writeLog(data, txEvent("preview", txId, key, 1));

    Map<String, byte[]> r2 = Map.of("preview/tx/" + txId, tx);
    CapturedTxFeed feed =
        new CapturedTxFeed(data, tmp.resolve("state"), s -> Optional.ofNullable(r2.get(s)));

    List<CapturedTxFeed.CapturedTx> got = new ArrayList<>();
    assertEquals(1, feed.drainOnce(got::add));
    assertEquals(1, got.size());
    assertEquals("preview", got.get(0).network());
    assertEquals(txId, got.get(0).txId());
    assertFalse(got.get(0).decoded().body().inputs().isEmpty(), "the decoded tx must carry inputs");
  }

  @Test
  void dedupsTheSameTxSeenByManySensors(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] tx = standaloneTx();
    String txId = txIdOf(tx);
    String key = "raw/preview/tx/" + txId;
    // Same object key (same tx), three sensors.
    writeLog(
        data,
        txEvent("preview", txId, key, 1),
        txEvent("preview", txId, key, 2),
        txEvent("preview", txId, key, 3));

    Map<String, byte[]> r2 = Map.of("preview/tx/" + txId, tx);
    CapturedTxFeed feed =
        new CapturedTxFeed(data, tmp.resolve("state"), s -> Optional.ofNullable(r2.get(s)));

    List<CapturedTxFeed.CapturedTx> got = new ArrayList<>();
    assertEquals(1, feed.drainOnce(got::add), "processed once across all three sensors");
    assertEquals(1, got.size());
  }

  @Test
  void skipsUnavailableBodyThenResumes(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] tx = standaloneTx();
    String txId = txIdOf(tx);
    writeLog(data, txEvent("preview", txId, "raw/preview/tx/" + txId, 1));

    Map<String, byte[]> r2 = new HashMap<>(); // body absent at first
    CapturedTxFeed feed =
        new CapturedTxFeed(data, tmp.resolve("state"), s -> Optional.ofNullable(r2.get(s)));

    List<CapturedTxFeed.CapturedTx> got = new ArrayList<>();
    assertEquals(0, feed.drainOnce(got::add), "absent body is skipped (not marked)");
    assertEquals(0, feed.processedCount());

    r2.put("preview/tx/" + txId, tx); // body appears
    assertEquals(1, feed.drainOnce(got::add), "resumes once the body lands in R2");
    assertEquals(1, got.size());
  }

  @Test
  void idempotentAcrossPasses(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] tx = standaloneTx();
    String txId = txIdOf(tx);
    writeLog(data, txEvent("preview", txId, "raw/preview/tx/" + txId, 1));
    Map<String, byte[]> r2 = Map.of("preview/tx/" + txId, tx);
    CapturedTxFeed feed =
        new CapturedTxFeed(data, tmp.resolve("state"), s -> Optional.ofNullable(r2.get(s)));

    List<CapturedTxFeed.CapturedTx> got = new ArrayList<>();
    assertEquals(1, feed.drainOnce(got::add));
    assertEquals(0, feed.drainOnce(got::add), "already-processed tx is not re-ingested");
    assertEquals(1, got.size());
  }

  @Test
  void presentButUndecodableBodyIsMarkedNotRetried(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    String txId = HexFormat.of().formatHex(new byte[32]); // any key
    writeLog(data, txEvent("preview", txId, "raw/preview/tx/" + txId, 1));
    Map<String, byte[]> r2 = Map.of("preview/tx/" + txId, new byte[] {1, 2, 3}); // garbage
    CapturedTxFeed feed =
        new CapturedTxFeed(data, tmp.resolve("state"), s -> Optional.ofNullable(r2.get(s)));

    List<CapturedTxFeed.CapturedTx> got = new ArrayList<>();
    assertEquals(1, feed.drainOnce(got::add), "present-but-bad body counts as processed");
    assertTrue(got.isEmpty(), "an undecodable tx is never handed to the sink");
    assertEquals(1, feed.processedCount());
    assertEquals(0, feed.drainOnce(got::add), "not retried");
  }

  @Test
  void malformedRawObjectKeyDoesNotFetch(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    String txId = "00".repeat(32);
    writeLog(data, txEvent("preview", txId, "raw/preview/tx/abcd", 1));
    List<String> fetched = new ArrayList<>();
    CapturedTxFeed feed =
        new CapturedTxFeed(
            data,
            tmp.resolve("state"),
            s -> {
              fetched.add(s);
              return Optional.empty();
            });

    List<CapturedTxFeed.CapturedTx> got = new ArrayList<>();
    assertEquals(1, feed.drainOnce(got::add), "malformed key is permanently skipped");
    assertTrue(fetched.isEmpty(), "malformed key must not reach the coordinator fetcher");
    assertTrue(got.isEmpty(), "malformed key is never handed to the sink");
    assertEquals(1, feed.processedCount());
  }

  @Test
  void resumesProcessedSetAfterRestart(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    Path state = tmp.resolve("state");
    byte[] tx = standaloneTx();
    String txId = txIdOf(tx);
    writeLog(data, txEvent("preview", txId, "raw/preview/tx/" + txId, 1));
    Map<String, byte[]> r2 = Map.of("preview/tx/" + txId, tx);

    List<CapturedTxFeed.CapturedTx> got = new ArrayList<>();
    assertEquals(
        1,
        new CapturedTxFeed(data, state, s -> Optional.ofNullable(r2.get(s))).drainOnce(got::add));

    // A fresh instance over the same state dir must not re-ingest the already-processed tx.
    CapturedTxFeed restarted = new CapturedTxFeed(data, state, s -> Optional.ofNullable(r2.get(s)));
    assertEquals(0, restarted.drainOnce(got::add), "the processed set is reloaded on restart");
    assertEquals(1, got.size());
  }
}
