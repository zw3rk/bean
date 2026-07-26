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
package com.zw3rk.bean.sentry.enricher.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.sentry.body.BodyFetcher;
import com.zw3rk.bean.sentry.enricher.CoordinatorEnricher;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #59 — the enricher throughput fix (incremental replay via a persisted offset +
 * bounded-parallel coordinator fetches with a per-fetch timeout). The <b>correctness</b> obligation
 * of that change is that it must not alter <em>which</em> bodies get enriched: an incremental
 * multi-pass run (fold each delta as the log grows, fetch in parallel) and a fresh full single-pass
 * run over the same final log must emit the <b>same set</b> of {@code block_contents} / {@code
 * tx_identity} rows (order differs — the fetches are parallel). This mirrors the fork-tracker's
 * {@code incrementalReplayAcrossAppendsMatchesFreshFullReplay} property (#52).
 *
 * <p>The bodies are all content-address-VALID (each R2 key's idhex is the body's real Cardano txid
 * / header hash), so the fail-closed D3 gate accepts them and the full fetch → verify → enrich →
 * write path is exercised across many parallel fetches and multiple offset resumes.
 */
final class Regression_enricher_incremental_parallel_59 {

  private static final byte[] SHA32 = filled((byte) 0xAB);

  @Test
  @Timeout(60)
  void incrementalMultiPassMatchesFullSinglePass(@TempDir Path tmp) throws Exception {
    final int txCount = 240; // spans many parallel fetches (default concurrency 32) across batches
    final int batches = 6;

    Path data = Files.createDirectories(tmp.resolve("data"));
    Path incrementalOut = tmp.resolve("out-incremental");
    Path fullOut = tmp.resolve("out-full");

    // The shared R2 body map (suffix → bytes): every distinct tx plus one real Conway block.
    Map<String, byte[]> r2 = new HashMap<>();
    for (int ttl = 1; ttl <= txCount; ttl++) {
      byte[] body = tx(ttl);
      r2.put("preview/tx/" + realTxId(body), body);
    }
    byte[] block = blockFixture();
    r2.put("preview/block/" + realBlockHash(block), block);
    BodyFetcher fetcher = s -> Optional.ofNullable(r2.get(s));

    // ── Incremental: append the events in batches, running a pass after each append. ─────────────
    CoordinatorEnricher incremental = new CoordinatorEnricher(data, incrementalOut, fetcher);
    int perBatch = txCount / batches;
    for (int b = 0; b < batches; b++) {
      for (int i = 0; i < perBatch; i++) {
        int ttl = b * perBatch + i + 1;
        byte[] body = tx(ttl);
        String id = realTxId(body);
        appendTxBody(data, id, "raw/preview/tx/" + id);
      }
      if (b == batches / 2) {
        // Sneak the block into the middle batch so both blocks and txs cross an offset resume.
        String id = realBlockHash(block);
        appendBlockBody(data, id, "raw/preview/block/" + id);
      }
      incremental.enrichOnce();
    }
    incremental.enrichOnce(); // a final settling pass

    // ── Full: a fresh enricher over the completed log, one pass. ─────────────────────────────────
    CoordinatorEnricher full = new CoordinatorEnricher(data, fullOut, fetcher);
    full.enrichOnce();

    // ── The SET of emitted rows must be identical (order may differ). ────────────────────────────
    assertEquals(
        rows(fullOut.resolve("tx_identity.jsonl")),
        rows(incrementalOut.resolve("tx_identity.jsonl")),
        "tx_identity row set: incremental multi-pass ≡ full single-pass");
    assertEquals(
        rows(fullOut.resolve("block_contents.jsonl")),
        rows(incrementalOut.resolve("block_contents.jsonl")),
        "block_contents row set: incremental multi-pass ≡ full single-pass");
    assertEquals(txCount, rows(fullOut.resolve("tx_identity.jsonl")).size(), "every tx enriched");
    assertEquals(1, rows(fullOut.resolve("block_contents.jsonl")).size(), "the block enriched");

    // No content-address rejects and no leftover pending — every body was valid + available.
    assertEquals(0, incremental.mismatchCount());
    assertEquals(0, incremental.pendingCount());
    assertFalse(
        Files.exists(incrementalOut.resolve(".enricher-pending.txt")),
        "the pending queue drains to nothing when everything is available");
  }

  /** The distinct set of JSONL rows in a file (empty set if the file is absent). */
  private static Set<String> rows(Path file) throws IOException {
    return Files.exists(file) ? new HashSet<>(Files.readAllLines(file)) : new HashSet<>();
  }

  // ── content-address fixtures (as in CoordinatorEnricherTest) ─────────────────

  private static byte[] tx(int ttl) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(1)
        .writeUInt(3)
        .writeUInt(ttl)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static String realTxId(byte[] tx) {
    return HexFormat.of().formatHex(ConwayTx.txId(ConwayTx.rawItems(tx).get(0)));
  }

  private static byte[] blockFixture() {
    try (var in =
        Regression_enricher_incremental_parallel_59.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String realBlockHash(byte[] block) {
    return HexFormat.of().formatHex(BlockView.decode(block).headerHash());
  }

  private static byte[] filled(byte b) {
    byte[] a = new byte[32];
    Arrays.fill(a, b);
    return a;
  }

  private static void appendTxBody(Path data, String idHex, String rawKey) throws Exception {
    appendEvent(
        data,
        new SentryPayload.TxBodySeen(
            HexFormat.of().parseHex(idHex),
            SHA32,
            3L,
            SentryPayload.VerifyStatus.OK,
            rawKey,
            "OK"));
  }

  private static void appendBlockBody(Path data, String idHex, String rawKey) throws Exception {
    appendEvent(
        data,
        new SentryPayload.BlockBodySeen(
            HexFormat.of().parseHex(idHex),
            SHA32,
            42L,
            7L,
            0L,
            rawKey,
            SentryPayload.VerifyStatus.OK));
  }

  private static void appendEvent(Path data, SentryPayload payload) throws Exception {
    SentryEvent event =
        new SentryEvent(
            SentryEvent.SCHEMA_VERSION,
            "evt",
            "sensor",
            "boot",
            1L,
            1_780_000_000_000_000_000L,
            1L,
            0L,
            "conn",
            "hmac",
            "default",
            "preview",
            2L,
            "global-dedup",
            "bean-sentry/test",
            payload);
    try (FileChannel ch =
        FileChannel.open(
            data.resolve("events.cbor.log"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event));
    }
  }
}
