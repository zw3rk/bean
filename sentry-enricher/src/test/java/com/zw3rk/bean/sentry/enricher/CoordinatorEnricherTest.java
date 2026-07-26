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
package com.zw3rk.bean.sentry.enricher;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.sentry.body.BodyFetcher;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The GLOBAL_DEDUP enricher: event-log → coordinator fetch → enrich + idempotency (no live HTTP),
 * with the fail-closed content-address gate (a fetched body must hash to the {@code idhex} its R2
 * key claims, else it is skipped + counted, never enriched).
 */
final class CoordinatorEnricherTest {

  private static final byte[] SHA32 = filled((byte) 0xCD);

  // ── content-address fixtures ────────────────────────────────────────────────

  /** A well-formed standalone Conway tx {@code [{3: ttl}, {}, true, null]} — body varies by ttl. */
  private static byte[] tx(int ttl) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeMapHeader(1) // body = {3 (ttl): ttl}
        .writeUInt(3)
        .writeUInt(ttl)
        .writeMapHeader(0) // witness set
        .writeBool(true) // is_valid
        .writeNull() // auxiliary data
        .toByteArray();
  }

  /**
   * The real Cardano txid (Blake2b-256 of the tx body) — the {@code idhex} the R2 key must carry.
   */
  private static String realTxId(byte[] tx) {
    return HexFormat.of().formatHex(ConwayTx.txId(ConwayTx.rawItems(tx).get(0)));
  }

  private static byte[] blockFixture() {
    try (var in =
        CoordinatorEnricherTest.class.getResourceAsStream("/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The real block hash (Blake2b-256 of the header CBOR) — the block's {@code idhex}. */
  private static String realBlockHash(byte[] block) {
    return HexFormat.of().formatHex(BlockView.decode(block).headerHash());
  }

  // ── existing orchestration behaviour ─────────────────────────────────────────

  @Test
  void keySuffixAcceptsOnlyStrictRawBodyKeys() {
    String id = "ab".repeat(32);
    assertEquals(
        Optional.of("preview/tx/" + id), CoordinatorEnricher.keySuffix("raw/preview/tx/" + id));
    assertEquals(Optional.empty(), CoordinatorEnricher.keySuffix("raw/preview/tx/abcd"));
    assertEquals(Optional.empty(), CoordinatorEnricher.keySuffix("preview/tx/" + id));
  }

  @Test
  void fetchesAndEnrichesABodyEventThenSkipsItOnReplay(@TempDir Path tmp) throws Exception {
    // A content-address-VALID tx: the R2 key's idhex is the body's real Cardano txid, so it passes
    // the gate and exercises the full fetch → verify → enrich → write → idempotency path.
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] body = tx(100);
    String idHex = realTxId(body);
    String rawKey = "raw/preview/tx/" + idHex;
    appendTxBody(data, idHex, rawKey);

    Map<String, byte[]> r2 = Map.of("preview/tx/" + idHex, body);
    BodyFetcher fetcher = s -> Optional.ofNullable(r2.get(s));

    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher = new CoordinatorEnricher(data, out, fetcher);

    assertEquals(1, enricher.enrichOnce(), "fetched + verified + enriched the one body");
    assertEquals(
        1, Files.readAllLines(out.resolve("tx_identity.jsonl")).size(), "one tx_identity row");
    assertEquals(0, enricher.mismatchCount(), "a matching body is not a mismatch");
    assertEquals(1, enricher.processedCount());
    assertEquals(0, enricher.enrichOnce(), "idempotent — the body is already in the ledger");
  }

  @Test
  void leavesAnUnavailableBodyUnmarkedToRetry(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] id = filled((byte) 0x11);
    appendTxBody(
        data, HexFormat.of().formatHex(id), "raw/preview/tx/" + HexFormat.of().formatHex(id));
    // Fetcher returns nothing (body not yet in R2).
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, tmp.resolve("out"), s -> Optional.empty());
    assertEquals(0, enricher.enrichOnce(), "no body available → nothing enriched");
    assertEquals(0, enricher.processedCount(), "and not marked processed — it will retry");
    assertEquals(0, enricher.mismatchCount(), "a fetch miss is not a content-address mismatch");
  }

  @Test
  void malformedRawObjectKeyDoesNotFetch(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    appendTxBody(data, "ff".repeat(32), "raw/preview/tx/abcd");
    List<String> fetched = new ArrayList<>();
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(
            data,
            tmp.resolve("out"),
            s -> {
              fetched.add(s);
              return Optional.empty();
            });

    assertEquals(0, enricher.enrichOnce());
    assertTrue(fetched.isEmpty(), "malformed key must not reach the coordinator fetcher");
  }

  // ── content-address gate: tx ─────────────────────────────────────────────────

  @Test
  void rejectsTamperedTxBodyAndCounts(@TempDir Path tmp) throws Exception {
    // The R2 key claims txid(tx(100)) but the served object is tx(101) — a single flipped body byte
    // (ttl 100→101) that re-hashes to a different txid. Fail-closed: never enriched, counted.
    Path data = Files.createDirectories(tmp.resolve("data"));
    String claimed = realTxId(tx(100));
    String rawKey = "raw/preview/tx/" + claimed;
    appendTxBody(data, claimed, rawKey);

    Map<String, byte[]> r2 = Map.of("preview/tx/" + claimed, tx(101)); // tampered body
    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));

    assertEquals(0, enricher.enrichOnce(), "a mis-hashing body is not enriched");
    assertFalse(Files.exists(out.resolve("tx_identity.jsonl")), "no tx_identity row emitted");
    assertEquals(1, enricher.mismatchCount(), "the mismatch is counted");
    assertEquals(1, enricher.processedCount(), "terminal — a known-bad object is not re-fetched");
    assertEquals(0, enricher.enrichOnce(), "idempotent — not re-counted on replay");
    assertEquals(1, enricher.mismatchCount());
  }

  @Test
  void rejectsWrongKeyTxBody(@TempDir Path tmp) throws Exception {
    // A perfectly valid tx served under a wrong (but well-formed) key → rejected, not enriched.
    Path data = Files.createDirectories(tmp.resolve("data"));
    String wrongKey = "dd".repeat(32);
    String rawKey = "raw/preview/tx/" + wrongKey;
    appendTxBody(data, wrongKey, rawKey);

    Map<String, byte[]> r2 = Map.of("preview/tx/" + wrongKey, tx(100));
    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));

    assertEquals(0, enricher.enrichOnce(), "a body under the wrong key is rejected");
    assertFalse(Files.exists(out.resolve("tx_identity.jsonl")));
    assertEquals(1, enricher.mismatchCount());
  }

  @Test
  void rejectsUndecodableTxBody(@TempDir Path tmp) throws Exception {
    // A body that cannot be decoded cannot be hash-verified → fail-closed → skipped + counted.
    Path data = Files.createDirectories(tmp.resolve("data"));
    String claimed = "ee".repeat(32);
    String rawKey = "raw/preview/tx/" + claimed;
    appendTxBody(data, claimed, rawKey);

    Map<String, byte[]> r2 = Map.of("preview/tx/" + claimed, new byte[] {1, 2, 3});
    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));

    assertEquals(0, enricher.enrichOnce(), "an undecodable body is not trusted");
    assertFalse(Files.exists(out.resolve("tx_identity.jsonl")));
    assertEquals(1, enricher.mismatchCount());
  }

  @Test
  void quarantinesTamperedBodyForForensicsInsteadOfDroppingIt(@TempDir Path tmp) throws Exception {
    // Verify-and-FLAG (owner forensic directive, sentry-mempool-feed.md): a mis-hashing body must
    // NOT be silently dropped — it is exactly the adversarial sample forensics needs. It stays OUT
    // of the trusted output (tx_identity.jsonl feeds have_body / serving) but is RECORDED in
    // quarantine.jsonl (captured-and-flagged), retrievable with its key + claimed vs computed id;
    // the raw bytes also remain in R2. This is the reframe of the CLOUD-01/D2/D3 fail-closed gate:
    // still fail-closed for TRUST, but capture-all for FORENSICS.
    Path data = Files.createDirectories(tmp.resolve("data"));
    String claimed = realTxId(tx(100));
    String rawKey = "raw/preview/tx/" + claimed;
    appendTxBody(data, claimed, rawKey);

    Map<String, byte[]> r2 =
        Map.of("preview/tx/" + claimed, tx(101)); // tampered body (ttl 100→101)
    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));

    assertEquals(0, enricher.enrichOnce(), "a mis-hashing body is never trusted (not enriched)");
    assertFalse(Files.exists(out.resolve("tx_identity.jsonl")), "kept OUT of the trusted output");
    assertEquals(1, enricher.mismatchCount(), "still counted as a content-address mismatch");

    // Captured-and-flagged: one quarantine row, carrying the object key + claimed + computed id.
    assertEquals(1, enricher.quarantineCount(), "the flagged body is recorded, not dropped");
    List<String> q = Files.readAllLines(out.resolve("quarantine.jsonl"));
    assertEquals(1, q.size(), "exactly one quarantine row");
    assertTrue(q.get(0).contains("\"key\":\"" + rawKey + "\""), "quarantine row carries the key");
    assertTrue(q.get(0).contains("\"kind\":\"tx\""), "carries the kind");
    assertTrue(q.get(0).contains("\"claimed_id\":\"" + claimed + "\""), "carries the claimed id");
    assertTrue(q.get(0).contains("\"computed_id\":\"" + realTxId(tx(101)) + "\""), "computed id");

    // Terminal + idempotent: a known-bad object is not re-quarantined on replay.
    assertEquals(0, enricher.enrichOnce(), "idempotent — not re-recorded");
    assertEquals(1, enricher.quarantineCount());
    assertEquals(1, Files.readAllLines(out.resolve("quarantine.jsonl")).size());
  }

  // ── content-address gate: block ──────────────────────────────────────────────

  @Test
  void verifiesAndEnrichesAMatchingBlock(@TempDir Path tmp) throws Exception {
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] block = blockFixture();
    String idHex = realBlockHash(block);
    String rawKey = "raw/preview/block/" + idHex;
    appendBlockBody(data, idHex, rawKey);

    Map<String, byte[]> r2 = Map.of("preview/block/" + idHex, block);
    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));

    assertEquals(1, enricher.enrichOnce(), "a correctly-keyed block verifies + enriches");
    assertEquals(1, Files.readAllLines(out.resolve("block_contents.jsonl")).size());
    assertEquals(0, enricher.mismatchCount());
  }

  @Test
  void rejectsMisKeyedBlockAndCounts(@TempDir Path tmp) throws Exception {
    // The real Conway block served under a wrong block-hash key → header hash ≠ key → rejected.
    Path data = Files.createDirectories(tmp.resolve("data"));
    byte[] block = blockFixture();
    String wrongKey = "cc".repeat(32);
    String rawKey = "raw/preview/block/" + wrongKey;
    appendBlockBody(data, wrongKey, rawKey);

    Map<String, byte[]> r2 = Map.of("preview/block/" + wrongKey, block);
    Path out = tmp.resolve("out");
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));

    assertEquals(0, enricher.enrichOnce(), "a mis-keyed block is not enriched");
    assertFalse(Files.exists(out.resolve("block_contents.jsonl")));
    assertEquals(1, enricher.mismatchCount());
    assertEquals(1, enricher.processedCount(), "terminal — not re-fetched");
  }

  // ── #59: incremental replay (persisted offset) ──────────────────────────────

  @Test
  void persistsAndAdvancesReplayOffsetAcrossAppends(@TempDir Path tmp) throws Exception {
    // Each pass must fold only the bytes appended since the last — the offset is persisted next to
    // processed.txt and advances to the log size. A second pass over an extended log enriches only
    // the newly-appended body, never re-reading the prefix.
    Path data = Files.createDirectories(tmp.resolve("data"));
    Path out = tmp.resolve("out");
    Path offsetFile = out.resolve(".enricher-replay-offset");
    Path log = data.resolve("events.cbor.log");

    byte[] bodyA = tx(100);
    String idA = realTxId(bodyA);
    appendTxBody(data, idA, "raw/preview/tx/" + idA);

    Map<String, byte[]> r2 = new java.util.HashMap<>();
    r2.put("preview/tx/" + idA, bodyA);
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));

    assertEquals(1, enricher.enrichOnce(), "pass 1 enriches body A");
    long sizeAfterA = Files.size(log);
    assertEquals(
        sizeAfterA,
        Long.parseLong(Files.readString(offsetFile).trim()),
        "offset persisted at the log size after pass 1");

    // Append a second body and a second pass — only body B is folded (the offset skips A's bytes).
    byte[] bodyB = tx(200);
    String idB = realTxId(bodyB);
    appendTxBody(data, idB, "raw/preview/tx/" + idB);
    r2.put("preview/tx/" + idB, bodyB);

    assertEquals(1, enricher.enrichOnce(), "pass 2 enriches only the newly-appended body B");
    assertEquals(
        Files.size(log),
        Long.parseLong(Files.readString(offsetFile).trim()),
        "offset advanced to the new log size");
    assertEquals(
        2,
        Files.readAllLines(out.resolve("tx_identity.jsonl")).size(),
        "both bodies enriched once");
  }

  @Test
  void shrinkGuardResetsOffsetWhenLogTruncated(@TempDir Path tmp) throws Exception {
    // A truncation/rotation drops the log below our resume offset — the shrink guard rewinds to 0
    // so we re-replay from the start (dedup via processed.txt keeps it idempotent).
    Path data = Files.createDirectories(tmp.resolve("data"));
    Path out = tmp.resolve("out");
    Path log = data.resolve("events.cbor.log");

    byte[] bodyA = tx(100);
    String idA = realTxId(bodyA);
    appendTxBody(data, idA, "raw/preview/tx/" + idA);
    Map<String, byte[]> r2 = new java.util.HashMap<>();
    r2.put("preview/tx/" + idA, bodyA);
    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2.get(s)));
    assertEquals(1, enricher.enrichOnce());
    long offsetAfterA =
        Long.parseLong(Files.readString(out.resolve(".enricher-replay-offset")).trim());
    assertTrue(offsetAfterA > 0, "offset advanced past body A");

    // A rotation truncates the log below our resume offset. The next pass must detect size < offset
    // and rewind to 0 rather than skip to a now-invalid position.
    Files.write(log, new byte[0]);
    assertEquals(0, enricher.enrichOnce(), "nothing to fold on the freshly-truncated log");
    assertEquals(
        0L,
        Long.parseLong(Files.readString(out.resolve(".enricher-replay-offset")).trim()),
        "shrink guard rewound the offset to 0");

    // A fresh body written after the rotation is folded from the rewound offset.
    byte[] bodyB = tx(200);
    String idB = realTxId(bodyB);
    appendTxBody(data, idB, "raw/preview/tx/" + idB);
    r2.put("preview/tx/" + idB, bodyB);
    assertEquals(1, enricher.enrichOnce(), "body B is folded after the rewind");
    assertEquals(
        Files.size(log),
        Long.parseLong(Files.readString(out.resolve(".enricher-replay-offset")).trim()),
        "offset re-anchored to the new (smaller) log");
  }

  @Test
  void resumesOffsetAndPendingOnRestart(@TempDir Path tmp) throws Exception {
    // A body missing from R2 in pass 1 is left pending (offset still advances past its event). A
    // fresh enricher (a restart) must resume the persisted offset AND the persisted pending queue,
    // so once the body appears it is still enriched — the property that keeps the accept set equal
    // to a full-from-0 replay. If pending were not persisted, the offset would strand body B.
    Path data = Files.createDirectories(tmp.resolve("data"));
    Path out = tmp.resolve("out");

    byte[] bodyA = tx(100);
    String idA = realTxId(bodyA);
    appendTxBody(data, idA, "raw/preview/tx/" + idA);
    byte[] bodyB = tx(200);
    String idB = realTxId(bodyB);
    appendTxBody(data, idB, "raw/preview/tx/" + idB);

    // Session 1: only body A is in R2 → A enriched, B pending.
    Map<String, byte[]> r2a = Map.of("preview/tx/" + idA, bodyA);
    CoordinatorEnricher s1 =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2a.get(s)));
    assertEquals(1, s1.enrichOnce(), "session 1 enriches only the available body A");
    assertEquals(1, s1.pendingCount(), "body B is queued pending (its R2 object is not up yet)");
    assertTrue(Files.exists(out.resolve(".enricher-pending.txt")), "pending queue persisted");
    assertEquals(
        Files.size(data.resolve("events.cbor.log")),
        Long.parseLong(Files.readString(out.resolve(".enricher-replay-offset")).trim()),
        "offset advanced past B's event even though B is pending");

    // Session 2 (restart): body B is now in R2. The replay finds no new bytes (offset at EOF); B is
    // recovered solely from the persisted pending queue.
    Map<String, byte[]> r2b = Map.of("preview/tx/" + idA, bodyA, "preview/tx/" + idB, bodyB);
    CoordinatorEnricher s2 =
        new CoordinatorEnricher(data, out, s -> Optional.ofNullable(r2b.get(s)));
    assertEquals(1, s2.enrichOnce(), "session 2 recovers the previously-pending body B");
    assertEquals(0, s2.pendingCount(), "the pending queue drains once B is enriched");
    assertFalse(Files.exists(out.resolve(".enricher-pending.txt")), "empty pending queue removed");
    assertEquals(
        2,
        Files.readAllLines(out.resolve("tx_identity.jsonl")).size(),
        "both bodies enriched once");
  }

  // ── #59: bounded-parallel fetch with a per-fetch timeout ─────────────────────

  @Test
  @Timeout(30)
  void hungFetchIsDroppedAndCountedNotStalling(@TempDir Path tmp) throws Exception {
    // One body's fetch hangs; a good body's fetch is instant. With a short per-fetch timeout the
    // pass must NOT stall on the hung body: it drops+counts it (kept pending for retry) and still
    // enriches the good one. A serial one-at-a-time fetch would park the whole pass on the hang.
    Path data = Files.createDirectories(tmp.resolve("data"));
    Path out = tmp.resolve("out");

    byte[] good = tx(100);
    String goodId = realTxId(good);
    appendTxBody(data, goodId, "raw/preview/tx/" + goodId);
    byte[] hung = tx(200);
    String hungId = realTxId(hung);
    appendTxBody(data, hungId, "raw/preview/tx/" + hungId);

    String hungSuffix = "preview/tx/" + hungId;
    AtomicInteger hangEntries = new AtomicInteger();
    BodyFetcher fetcher =
        suffix -> {
          if (suffix.equals(hungSuffix)) {
            hangEntries.incrementAndGet();
            try {
              Thread.sleep(60_000); // interrupted by the per-fetch timeout's cancel(true)
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return Optional.empty();
          }
          return suffix.equals("preview/tx/" + goodId) ? Optional.of(good) : Optional.empty();
        };

    CoordinatorEnricher enricher =
        new CoordinatorEnricher(data, out, fetcher, 8, Duration.ofMillis(300));

    assertEquals(1, enricher.enrichOnce(), "the good body is enriched despite the hung fetch");
    assertEquals(1, enricher.timeoutCount(), "the hung body is counted as a timeout");
    assertEquals(1, enricher.pendingCount(), "and kept pending for a later retry, not marked done");
    assertEquals(
        1,
        Files.readAllLines(out.resolve("tx_identity.jsonl")).size(),
        "exactly one tx_identity row");
    assertTrue(hangEntries.get() >= 1, "the hung fetch was actually attempted");
  }

  // ── helpers ──────────────────────────────────────────────────────────────────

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
