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

import com.zw3rk.bean.sentry.event.BodyKeys;
import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * The GLOBAL_DEDUP enricher: in that profile the captured bodies live in R2 (not the ingest's local
 * store), so this replays the ingest's {@code events.cbor.log}, and for each {@code
 * block_body_seen} / {@code tx_body_seen} fetches the raw CBOR from the coordinator's public {@code
 * GET /v1/bodies/<network>/<kind>/<id>} (the event carries its {@code rawObjectKey}), then reuses
 * {@link BlockEnricher}/{@link TxEnricher} to write {@code block_contents.jsonl} / {@code
 * tx_identity.jsonl}.
 *
 * <p>A {@code processed.txt} ledger (keyed by {@code rawObjectKey}) makes passes incremental +
 * idempotent; a body not yet in R2 (fetch miss) is left unmarked and retried next pass. The body
 * fetcher is injected so the orchestration is unit-testable without a live coordinator.
 *
 * <p><b>Fail-closed content-address gate.</b> An R2 object is keyed {@code raw/<network>/<kind>/
 * <idhex>} where the {@code idhex} is the body's Cardano identity — for a {@code tx} its txid
 * ({@code Blake2b-256} of the {@code transaction_body}, matching {@code ConwayTx.txId}), for a
 * {@code block} its header hash ({@code Blake2b-256} of the wrapped header CBOR, matching {@code
 * BlockView.headerHash()}). Before emitting {@code tx_identity} / {@code block_contents} we
 * recompute that identity from the fetched bytes (the decode we run anyway already produces it) and
 * require it to equal the claimed {@code idhex}. A tampered or mis-keyed object — or one we cannot
 * decode, so cannot verify — is <em>kept out of the trusted output, counted ({@link
 * #mismatchCount()}), logged</em> ({@code content_address_mismatch}), and marked terminal so a
 * known-bad object is not re-fetched. It is never enriched or served as truth.
 *
 * <p><b>Verify-and-FLAG, not drop (owner forensic directive — {@code
 * lode/runbooks/sentry-mempool-feed.md}).</b> A flagged body is exactly the adversarial sample
 * forensics needs, so it is not silently dropped: it is also <em>recorded</em> to {@code
 * quarantine.jsonl} ({@link #quarantineCount()}) with its key + claimed/computed id, and its raw
 * bytes remain in R2. The split is the point — the trusted output ({@code block_contents} / {@code
 * tx_identity}, which feed {@code have_body} and every serving path) stays verified-only, while the
 * quarantine record (never a serving path) preserves the captured evidence.
 *
 * <p><b>Incremental replay + bounded-concurrency fetch (#59).</b> The feed is append-only and now
 * multi-GB, so folding the <em>whole</em> log every 30&nbsp;s pass (and fetching each body
 * serially, parking the poller on one {@code CompletableFuture} at a time) makes a post-outage
 * backlog catch-up crawl. Two bounds fix the throughput:
 *
 * <ol>
 *   <li><b>Incremental replay via a persisted offset.</b> This enricher is <em>stateful across
 *       {@link #enrichOnce} calls</em>: it keeps a byte offset into the log ({@code
 *       .enricher-replay-offset}, next to {@code processed.txt} so the two are reset together) and
 *       folds only the bytes appended since last pass ({@link CborEventLog#replayFrom}) — never
 *       re-reads the whole log. A shrink guard ({@code size < offset} ⇒ reset to 0), matching the
 *       fork-tracker, keeps us correct under a truncation/rotation. Because {@code processed.txt}
 *       dedups already-enriched bodies, resuming past them never re-fetches.
 *   <li><b>Bounded-parallel fetches with a per-fetch timeout.</b> Each body event is fetched on a
 *       virtual thread, at most {@link #concurrency} in flight (a {@link Semaphore} both bounds
 *       concurrency and backpressures the replay producer, so at most {@code concurrency} bodies
 *       are ever in memory — the delta is streamed, never buffered whole). A per-fetch {@code
 *       timeout} ({@link CompletableFuture#orTimeout}) drops+counts ({@link #timeoutCount()}) a
 *       hung/slow body and continues, so one stuck fetch never stalls the pass; the body stays
 *       pending and is retried next pass.
 * </ol>
 *
 * <p><b>Retry across the offset (the {@code pending} queue).</b> Advancing the offset past a body
 * whose R2 object is not available yet — a fetch miss, an undecodable block (a future era), or a
 * timed-out fetch — would strand it: its event is now behind the offset and never re-read. To keep
 * the accept set identical to a full-from-0 replay, such bodies go on an in-memory {@code pending}
 * queue (keyed by {@code rawObjectKey}, deduped) that is retried every pass and persisted ({@code
 * .enricher-pending.txt}) so a restart resumes them too. The queue is bounded by the count of
 * captured-but-not-yet-uploaded bodies (operationally tiny), never by the log size. A body is
 * removed from it the pass it turns terminal (enriched or content-address-rejected).
 *
 * <p><b>Equivalence.</b> Because misses are retried from the pending queue rather than dropped, an
 * incremental multi-pass run and a fresh full single-pass run over the same log emit the same
 * <em>set</em> of {@code block_contents} / {@code tx_identity} rows (order differs — fetches are
 * parallel); regression {@code Regression_enricher_incremental_parallel_59}.
 *
 * <p><b>Mutable state (rule-documented).</b> The replay offset and the {@code processed} / {@code
 * pending} ledgers are mutable — a deliberate, confined exception to the codebase's immutability
 * default, justified by not re-reading the whole log every interval. {@link #enrichOnce} is {@code
 * synchronized} so only one pass runs at a time; within a pass the fetch completions run on other
 * threads, so the shared ledgers are thread-safe (a concurrent set / map + atomics) and file
 * appends are serialized under {@code fileLock}. A fresh enricher rehydrates offset + pending from
 * disk.
 */
public final class CoordinatorEnricher implements Enricher {

  /** Default in-flight coordinator fetches — bounds parallelism and per-pass memory. */
  public static final int DEFAULT_CONCURRENCY = 32;

  /** Default per-fetch timeout — a hung/slow body is dropped, counted, and retried next pass. */
  public static final Duration DEFAULT_FETCH_TIMEOUT = Duration.ofSeconds(20);

  /**
   * Resolves a body by its {@code <network>/<kind>/<id>} key suffix; empty ⇒ not (yet) available.
   */
  public interface BodyFetcher extends Function<String, Optional<byte[]>> {}

  private final Path eventLog;
  private final Path blockOut;
  private final Path txOut;
  // Verify-and-FLAG (owner forensic directive): a content-address-mismatched body is captured here
  // (key + claimed/computed id + reason) instead of being silently dropped — the trusted output
  // (blockOut/txOut) stays verified-only, but the adversarial sample is retained for forensics.
  private final Path quarantineOut;
  private final Path processedFile;
  private final Path offsetFile;
  private final Path pendingFile;
  private final BodyFetcher fetcher;
  private final int concurrency;
  private final Duration fetchTimeout;

  // ── mutable ledgers, thread-safe: read by the replay producer, mutated by fetch completions
  // ──────
  private final Set<String> processed = ConcurrentHashMap.newKeySet();
  // Captured-but-not-yet-terminal bodies (miss / undecodable / timed-out) to retry next pass. Keyed
  // by rawObjectKey so a re-announced body is not queued twice. Persisted for restart durability.
  private final ConcurrentHashMap<String, BodyRef> pending = new ConcurrentHashMap<>();
  private final AtomicInteger mismatches = new AtomicInteger();
  private final AtomicInteger quarantined = new AtomicInteger();
  private final AtomicInteger timeouts = new AtomicInteger();
  private final Object fileLock = new Object(); // serializes all output/ledger file appends

  // Byte offset into events.cbor.log already folded into the ledgers (persisted). Only touched by
  // the single-threaded enrichOnce, so a plain field suffices.
  private long replayOffset;

  public CoordinatorEnricher(Path dataDir, Path outDir, BodyFetcher fetcher) {
    this(dataDir, outDir, fetcher, DEFAULT_CONCURRENCY, DEFAULT_FETCH_TIMEOUT);
  }

  /**
   * @param concurrency maximum in-flight coordinator fetches (must be positive)
   * @param fetchTimeout per-fetch wall-clock bound; a slower fetch is dropped+counted and retried
   */
  public CoordinatorEnricher(
      Path dataDir, Path outDir, BodyFetcher fetcher, int concurrency, Duration fetchTimeout) {
    if (concurrency <= 0) {
      throw new IllegalArgumentException("concurrency must be positive: " + concurrency);
    }
    if (fetchTimeout.isZero() || fetchTimeout.isNegative()) {
      throw new IllegalArgumentException("fetchTimeout must be positive: " + fetchTimeout);
    }
    this.eventLog = dataDir.resolve("events.cbor.log");
    try {
      Files.createDirectories(outDir);
    } catch (IOException e) {
      throw new UncheckedIOException("creating enricher out dir " + outDir, e);
    }
    this.blockOut = outDir.resolve("block_contents.jsonl");
    this.txOut = outDir.resolve("tx_identity.jsonl");
    this.quarantineOut = outDir.resolve("quarantine.jsonl");
    this.processedFile = outDir.resolve("processed.txt");
    // Co-located with processed.txt (NOT dataDir): the offset is only valid alongside the dedup
    // ledger it advanced with. Wiping the out dir to re-enrich must reset the offset too, else a
    // stale offset would skip every body before it with an empty ledger — a permanent gap.
    this.offsetFile = outDir.resolve(".enricher-replay-offset");
    this.pendingFile = outDir.resolve(".enricher-pending.txt");
    this.fetcher = fetcher;
    this.concurrency = concurrency;
    this.fetchTimeout = fetchTimeout;
    loadProcessed();
    this.replayOffset = loadOffset();
    loadPending();
  }

  /**
   * Fold the bytes appended since the last pass; fetch + enrich each not-yet-seen body (bounded
   * parallel), retrying any still-pending misses. Returns how many were enriched this pass.
   */
  public synchronized int enrichOnce() {
    long size;
    try {
      size = Files.exists(eventLog) ? Files.size(eventLog) : 0L;
    } catch (IOException e) {
      throw new UncheckedIOException("sizing " + eventLog, e);
    }
    // Shrink guard (matches the fork-tracker): the log fell below our resume offset (a
    // truncation/rotation), so the offset is stale — rewind to 0. Pending stays: those bodies are
    // keyed by content, independent of the log position, and still need enriching.
    if (size < replayOffset) {
      replayOffset = 0L;
    }

    AtomicInteger enriched = new AtomicInteger();
    // Keys dispatched this pass — local + single-threaded (only the producer touches it), so no
    // lock. Dedups retries against new events and a body re-announced twice within one delta.
    Set<String> dispatchedThisPass = new HashSet<>();

    ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    Semaphore gate = new Semaphore(concurrency);
    try {
      // 1) Retry the pending misses (a stable snapshot — completions mutate the live map).
      for (BodyRef ref : new ArrayList<>(pending.values())) {
        if (dispatchedThisPass.add(ref.rawObjectKey())) {
          dispatch(ref, pool, gate, enriched);
        }
      }
      // 2) Incremental replay: fold only the newly-appended bytes, dispatching each fresh body.
      replayOffset =
          CborEventLog.replayFrom(
              eventLog,
              replayOffset,
              event -> {
                switch (event.payload()) {
                  case SentryPayload.BlockBodySeen b ->
                      maybeDispatch(
                          b.rawObjectKey(),
                          hex(b.blockCborSha256()),
                          true,
                          dispatchedThisPass,
                          pool,
                          gate,
                          enriched);
                  case SentryPayload.TxBodySeen t ->
                      maybeDispatch(
                          t.rawObjectKey(),
                          hex(t.txCborSha256()),
                          false,
                          dispatchedThisPass,
                          pool,
                          gate,
                          enriched);
                  default -> {
                    /* not a body event */
                  }
                }
              });
      // Drain: acquire every permit — this blocks until each in-flight fetch has released its
      // permit inside its completion callback, i.e. all outcomes are applied (rows written, ledgers
      // updated) before we persist the offset. No futures are retained, so memory stays bounded.
      gate.acquireUninterruptibly(concurrency);
    } finally {
      pool.shutdownNow(); // interrupt any straggler (a timed-out fetch we already cancelled)
    }

    persistOffset();
    persistPending();
    return enriched.get();
  }

  /**
   * Producer-side gate: parse + dedup a body event and dispatch it for fetching. Runs on the single
   * replay thread. A malformed key never reaches the fetcher (matches the pre-#59 behaviour); an
   * already-terminal or already-in-flight body is skipped.
   */
  private void maybeDispatch(
      String rawObjectKey,
      String contentSha,
      boolean isBlock,
      Set<String> dispatchedThisPass,
      ExecutorService pool,
      Semaphore gate,
      AtomicInteger enriched) {
    Optional<BodyRef> ref = bodyRef(rawObjectKey, contentSha, isBlock);
    if (ref.isEmpty() || processed.contains(rawObjectKey)) {
      return;
    }
    if (dispatchedThisPass.add(rawObjectKey)) {
      dispatch(ref.get(), pool, gate, enriched);
    }
  }

  /**
   * Fetch {@code ref}'s body on a virtual thread (bounded by {@code gate}), with a per-fetch
   * timeout, then apply the outcome. Backpressure: {@code gate.acquire} on the producer thread
   * blocks once {@code concurrency} fetches are in flight, so the delta is streamed, never
   * buffered.
   */
  private void dispatch(BodyRef ref, ExecutorService pool, Semaphore gate, AtomicInteger enriched) {
    gate.acquireUninterruptibly(); // backpressure (producer thread)
    CompletableFuture<Outcome> cf = new CompletableFuture<>();
    Future<?> task =
        pool.submit(
            () -> {
              try {
                cf.complete(fetchAndVerify(ref));
              } catch (Throwable t) {
                cf.completeExceptionally(t); // never lose a permit to an escaped throwable
              }
            });
    cf.orTimeout(fetchTimeout.toMillis(), TimeUnit.MILLISECONDS)
        .whenComplete(
            (outcome, err) -> {
              try {
                if (err != null) {
                  task.cancel(true); // interrupt a hung fetch so its thread is not leaked
                  applyTimeoutOrError(ref, err);
                } else {
                  applyOutcome(outcome, enriched);
                }
              } catch (Throwable ignored) {
                // A completion callback must never escape (it would strand the permit below).
              } finally {
                gate.release();
              }
            });
  }

  /**
   * Fetch + decode + content-address-verify a body (pure w.r.t. this enricher's state; runs on a
   * fetch thread). Classifies the result into an {@link Outcome} the caller applies under {@code
   * fileLock}. The content-address gate here is byte-identical to the pre-#59 synchronous path.
   */
  private Outcome fetchAndVerify(BodyRef ref) {
    Optional<byte[]> body = fetcher.apply(ref.publicSuffix());
    if (body.isEmpty()) {
      return new Outcome.Miss(ref); // not in R2 yet — retry next pass
    }
    if (ref.isBlock()) {
      Optional<BlockContents> contents = BlockEnricher.enrich(ref.contentSha(), body.get());
      if (contents.isEmpty()) {
        // Non-Conway / undecodable: cannot recompute the header hash, so cannot verify. Not a
        // proven
        // mis-key (may be a future era) — leave pending to retry; never emitted, so never served.
        return new Outcome.Miss(ref);
      }
      // Content-address gate: the decoded block's header hash must equal the claimed idhex.
      if (!contents.get().blockHash().equals(ref.claimedIdHex())) {
        return new Outcome.Mismatch(ref, "block", ref.claimedIdHex(), contents.get().blockHash());
      }
      return new Outcome.Enriched(ref, true, contents.get().toJson());
    }
    TxIdentity identity = TxEnricher.enrich(ref.contentSha(), body.get());
    // Content-address gate, fail-closed: an undecodable body (empty id) or one whose recomputed
    // txid
    // differs from the claimed idhex is tampered / mis-keyed — skip, count, never emit.
    if (!identity.decoded() || !identity.txId().equals(ref.claimedIdHex())) {
      return new Outcome.Mismatch(ref, "tx", ref.claimedIdHex(), identity.txId());
    }
    return new Outcome.Enriched(ref, false, identity.toJson());
  }

  /** Apply a completed fetch outcome (fetch-thread; writes serialized under {@code fileLock}). */
  private void applyOutcome(Outcome outcome, AtomicInteger enriched) {
    switch (outcome) {
      case Outcome.Enriched e -> {
        appendLine(e.isBlock() ? blockOut : txOut, e.json());
        markProcessed(e.ref().rawObjectKey());
        pending.remove(e.ref().rawObjectKey());
        enriched.incrementAndGet();
      }
      case Outcome.Mismatch m -> {
        mismatches.incrementAndGet();
        System.err.printf(
            "⚠️ content_address_mismatch kind=%s key=%s claimed=%s computed=%s%n",
            m.kind(),
            m.ref().rawObjectKey(),
            m.claimed(),
            m.computed().isEmpty() ? "<undecodable>" : m.computed());
        // Verify-and-FLAG (owner forensic directive): record the flagged body in quarantine —
        // captured-and-retrievable with its key + claimed/computed id — instead of dropping it. It
        // is kept OUT of the trusted output above; only quarantine (never a serving path) sees it.
        appendLine(quarantineOut, quarantineJson(m));
        quarantined.incrementAndGet();
        markProcessed(m.ref().rawObjectKey()); // terminal: never trusted, never re-fetched
        pending.remove(m.ref().rawObjectKey());
      }
      case Outcome.Miss mi -> pending.put(mi.ref().rawObjectKey(), mi.ref()); // retry next pass
    }
  }

  /** A fetch timed out or threw: drop the body, count a timeout, and keep it pending for retry. */
  private void applyTimeoutOrError(BodyRef ref, Throwable err) {
    if (err instanceof TimeoutException) {
      timeouts.incrementAndGet();
      System.err.printf(
          "⏱️ fetch_timeout key=%s waited=%dms — dropped, will retry%n",
          ref.rawObjectKey(), fetchTimeout.toMillis());
    } else {
      System.err.printf(
          "⚠️ fetch_error key=%s cause=%s — will retry%n",
          ref.rawObjectKey(), err.getClass().getSimpleName());
    }
    pending.put(ref.rawObjectKey(), ref); // not terminal — a transient failure retries
  }

  /** {@code raw/<network>/<kind>/<idhex>} → an immutable fetch descriptor (empty if malformed). */
  private static Optional<BodyRef> bodyRef(
      String rawObjectKey, String contentSha, boolean isBlock) {
    if (rawObjectKey == null || rawObjectKey.isBlank()) {
      return Optional.empty();
    }
    return BodyKeys.parseStoreKey(rawObjectKey)
        .map(k -> new BodyRef(rawObjectKey, k.idHex(), k.publicSuffix(), contentSha, isBlock));
  }

  /** An immutable descriptor of one body to fetch + verify. */
  private record BodyRef(
      String rawObjectKey,
      String claimedIdHex,
      String publicSuffix,
      String contentSha,
      boolean isBlock) {}

  /** The classified result of one fetch, applied to the enricher's ledgers by the caller. */
  /**
   * One JSON object for {@code quarantine.jsonl}: a captured-but-unverified (content-address
   * flagged) body. All fields are hex ids / a validated {@code raw/…} key / the fixed kind+reason,
   * so plain concatenation needs no JSON escaping (matching {@link TxIdentity#toJson()}).
   */
  private static String quarantineJson(Outcome.Mismatch m) {
    return "{\"key\":\""
        + m.ref().rawObjectKey()
        + "\",\"kind\":\""
        + m.kind()
        + "\",\"claimed_id\":\""
        + m.claimed()
        + "\",\"computed_id\":\""
        + m.computed()
        + "\",\"content_sha\":\""
        + m.ref().contentSha()
        + "\",\"reason\":\"content_address_mismatch\"}";
  }

  private sealed interface Outcome {
    /** Verified body → one enriched JSONL row. */
    record Enriched(BodyRef ref, boolean isBlock, String json) implements Outcome {}

    /** Content-address gate failure (tampered / mis-keyed / undecodable tx) → counted, terminal. */
    record Mismatch(BodyRef ref, String kind, String claimed, String computed) implements Outcome {}

    /** Not (yet) available or an undecodable block (a future era) → retry next pass. */
    record Miss(BodyRef ref) implements Outcome {}
  }

  /**
   * Production fetcher: GET {@code <coordinatorUrl>/v1/bodies/<suffix>} → bytes (404/err ⇒ empty).
   */
  public static BodyFetcher httpFetcher(String coordinatorUrl) {
    String base = coordinatorUrl.endsWith("/") ? coordinatorUrl : coordinatorUrl + "/";
    HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    return suffix -> {
      try {
        HttpRequest req =
            HttpRequest.newBuilder(URI.create(base + "v1/bodies/" + suffix))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        HttpResponse<byte[]> resp = client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        return resp.statusCode() == 200 ? Optional.of(resp.body()) : Optional.empty();
      } catch (IOException | InterruptedException e) {
        if (e instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
        return Optional.empty(); // transient — retried next pass
      }
    };
  }

  /**
   * {@code raw/<network>/<tx|block>/<64-lowercase-hex>} → the coordinator path suffix {@code
   * <network>/<kind>/<id>}.
   */
  static Optional<String> keySuffix(String rawObjectKey) {
    return BodyKeys.publicSuffixForStoreKey(rawObjectKey);
  }

  // ── persistence ──────────────────────────────────────────────────────────────

  private void loadProcessed() {
    if (Files.exists(processedFile)) {
      try {
        processed.addAll(Files.readAllLines(processedFile));
      } catch (IOException e) {
        throw new UncheckedIOException("reading " + processedFile, e);
      }
    }
  }

  /** Resume the replay offset; a missing/garbled file simply starts from 0 (full replay). */
  private long loadOffset() {
    if (!Files.exists(offsetFile)) {
      return 0L;
    }
    try {
      String s = Files.readString(offsetFile).trim();
      long v = s.isEmpty() ? 0L : Long.parseLong(s);
      return Math.max(0L, v);
    } catch (IOException | NumberFormatException e) {
      return 0L; // corrupt offset ⇒ rebuild from the start (dedup makes it idempotent)
    }
  }

  /** Load the persisted pending queue: one {@code <0|1>\t<contentSha>\t<rawObjectKey>} per line. */
  private void loadPending() {
    if (!Files.exists(pendingFile)) {
      return;
    }
    try {
      for (String line : Files.readAllLines(pendingFile)) {
        if (line.isBlank()) {
          continue;
        }
        String[] parts = line.split("\t", 3);
        if (parts.length != 3) {
          continue;
        }
        boolean isBlock = "1".equals(parts[0]);
        bodyRef(parts[2], parts[1], isBlock).ifPresent(r -> pending.put(r.rawObjectKey(), r));
      }
    } catch (IOException e) {
      throw new UncheckedIOException("reading " + pendingFile, e);
    }
  }

  private void persistOffset() {
    writeAtomic(offsetFile, List.of(Long.toString(replayOffset)));
  }

  /**
   * Rewrite the pending queue (delete when empty) so a restart resumes exactly what still misses.
   */
  private void persistPending() {
    if (pending.isEmpty()) {
      try {
        Files.deleteIfExists(pendingFile);
      } catch (IOException e) {
        throw new UncheckedIOException("removing " + pendingFile, e);
      }
      return;
    }
    List<String> lines = new ArrayList<>(pending.size());
    for (BodyRef r : pending.values()) {
      lines.add((r.isBlock() ? "1" : "0") + "\t" + r.contentSha() + "\t" + r.rawObjectKey());
    }
    writeAtomic(pendingFile, lines);
  }

  private void markProcessed(String key) {
    processed.add(key);
    appendLine(processedFile, key);
  }

  private void appendLine(Path file, String line) {
    synchronized (fileLock) {
      try {
        Files.write(
            file,
            (line + "\n").getBytes(StandardCharsets.UTF_8),
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
      } catch (IOException e) {
        throw new UncheckedIOException("appending to " + file, e);
      }
    }
  }

  /**
   * Atomically replace {@code file} with {@code lines} (temp + move) — for the small state files.
   */
  private void writeAtomic(Path file, List<String> lines) {
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    try {
      StringBuilder sb = new StringBuilder();
      for (String l : lines) {
        sb.append(l).append('\n');
      }
      Files.writeString(
          tmp, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("writing " + file, e);
    }
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  // ── observability ────────────────────────────────────────────────────────────

  /**
   * Bodies given a terminal decision so far — enriched, <em>or</em> rejected by the content-address
   * gate (both are recorded in {@code processed.txt} so a re-scan skips them). For the service log.
   */
  public int processedCount() {
    return processed.size();
  }

  /**
   * Bodies rejected by the fail-closed content-address gate since boot — a fetched object whose
   * recomputed identity did not match the {@code idhex} its R2 key claims (tampered / mis-keyed),
   * or that could not be decoded to verify. An observability counter; it never gates enrichment.
   */
  public int mismatchCount() {
    return mismatches.get();
  }

  /**
   * Content-address-mismatched bodies recorded to {@code quarantine.jsonl} since boot (verify-and-
   * flag): captured-and-flagged adversarial samples, retrievable for forensics but never trusted or
   * served. Equals {@link #mismatchCount()} in steady state; an observability counter, never a
   * gate.
   */
  public int quarantineCount() {
    return quarantined.get();
  }

  /**
   * Fetches dropped by the per-fetch timeout since boot — a hung/slow coordinator body that did not
   * arrive within {@code fetchTimeout}. The body stays pending and is retried; an observability
   * counter, never a gate input.
   */
  public int timeoutCount() {
    return timeouts.get();
  }

  /** Bodies captured but not yet terminal (awaiting R2 / a future era) — retried each pass. */
  public int pendingCount() {
    return pending.size();
  }
}
