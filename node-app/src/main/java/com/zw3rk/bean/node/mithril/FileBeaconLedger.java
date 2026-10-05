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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.System.Logger.Level;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The MW1 implementation of {@link BeaconLedger} (plan {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I1, §5 MW1 row): a per-beacon
 * attempt ledger persisted under {@code <db>/mithril/ledger}, mirroring upstream's {@code
 * SignedBeaconStore} ({@code mithril-signer/.../certifier.rs:41-53}) closely enough to serve the
 * same purpose — answer "have I already dealt with this exact beacon" durably across a restart —
 * without needing a SQL dependency bean does not otherwise carry in this package.
 *
 * <h2>Format</h2>
 *
 * An append-only UTF-8 text log, one record per line: {@code <kind wire tag> <outcome name>
 * <attempt> <base64(beaconKey)>}. The beacon key is base64-encoded so the four whitespace-delimited
 * fields never need to guess where an arbitrary key (a JSON string, {@link Beacon#entityTypeJson})
 * ends — a format decision kept deliberately simple (no new JSON/CBOR dependency) because this
 * ledger's entire job is a handful of small, append-mostly records, not a general store.
 *
 * <h2>Recovery</h2>
 *
 * The full log is replayed into an in-memory map at construction. Only the <b>last</b> line may be
 * torn by a crash mid-{@link OutputStream#write}; a parse failure there is logged, the line dropped
 * (the record it would have added is simply missing — safe, since the caller that was mid-{@link
 * #record} will see {@link #attempts} as if that call never happened and retry), and the file
 * itself truncated to the last complete line (REVIEW round-2: without this, the next {@link
 * #appendLine} — opened in {@link StandardOpenOption#APPEND} — lands on the same physical line as
 * the torn fragment, which either silently loses that next record, if it ends up the new last line,
 * or turns it into a merged line that the next reopen quarantines with the rest of the file). A
 * parse failure anywhere <b>other</b> than the last line (or a file that is not valid UTF-8) is a
 * corrupt file, not an in-flight write: the file is moved aside to {@code entries.log.corrupt-<ts>}
 * at WARNING and the ledger starts empty, so a bad file never stops the node booting (plan section
 * 2 decision 5; the evidence is kept, not deleted). A compacted-away or lost beacon only costs a
 * redundant attempt, which the aggregator tolerates (upstream @ 3f6cb73f: a repeated signature is
 * an {@code insert or replace}, {@code
 * mithril-aggregator/src/database/query/single_signature/update_single_signature.rs:52}; a sealed
 * or expired open message answers 410, {@code
 * mithril-aggregator/src/http_server/routes/signatures_routes.rs:118-128}).
 *
 * <p><b>REVIEW round-3 (blocking #1) — a crash can tear the write exactly before the trailing
 * separator byte, leaving a last line whose content is complete and parses cleanly.</b> Round-2's
 * fix above only truncates a last line that fails to <em>parse</em>; it left a well-formed but
 * unterminated last line untouched. The next {@link #appendLine} then lands on that same physical
 * line (no separator between the two records), producing one merged line that a <em>later</em>
 * reopen fails to parse — and, because that merge makes it the new last line, the existing
 * torn-tail path above silently discards it whole, losing <b>both</b> the earlier terminal record
 * and the new one (or, if further records follow before that reopen, a quarantine of the whole file
 * instead). Unlike an unparsable last line, this one carries real, successfully-decoded
 * information, so {@link #load} does <b>not</b> discard it: it keeps the record (already applied to
 * {@link #state} the same as any other line) and instead repairs the <em>file</em> by appending the
 * single missing separator byte before returning, so the next {@link #appendLine} is guaranteed to
 * start a fresh physical line.
 *
 * <p><b>REVIEW round-4 — a torn write can land inside the base64 field itself, not only at the
 * line's edges.</b> {@link Base64.Decoder} does not require padding, so a crash that tears the
 * write mid-base64 can still decode cleanly to a shorter, never-matching {@code beaconKey} fragment
 * whenever the surviving prefix's length is not {@code ≡ 1 (mod 4)} — round-2/3's handling above
 * only distinguished "parses" from "does not parse" at the line level, so such a fragment looked
 * like a perfectly good (if separator-torn) record and was kept, or even repaired and kept forever
 * by the round-3 fix above. {@link #applyLine} now also requires every {@code beaconKey} to
 * round-trip through {@link Beacon#parse}, so a torn base64 fragment falls into the same
 * torn-tail-truncate path as any other unparsable last line instead of being treated as real data.
 *
 * <h2>Concurrency</h2>
 *
 * <p><b>REVIEW round-4 (Medium) / plan §8 item 7 — {@link #record} is one critical section.</b> The
 * existing-beacon check, the file append, and the in-memory {@link #state} update all happen inside
 * the same {@code synchronized (writeLock)} block, so two threads racing {@link #record} for the
 * same {@code (kind, beaconKey)} can never interleave a terminal write from one with a stale {@link
 * #state} entry from the other — {@link #handled} stays consistent with the file without needing a
 * restart to reconcile them. {@link #appendLine} keeps its own inner {@code
 * synchronized(writeLock)} (Java monitors are reentrant), and every other writer of {@link
 * #logFile} ({@link #terminateLastLine}, {@link #truncateTornTail}) already serializes on the same
 * lock.
 *
 * <h2>Terminal classification (this class's own policy decision)</h2>
 *
 * {@link BeaconLedger#handled}'s javadoc leaves "which outcomes are terminal" to the
 * implementation. This one treats {@link MithrilSignerLoop.TickOutcome#SIGNED}, {@link
 * MithrilSignerLoop.TickOutcome#ALREADY_SIGNED}, {@link MithrilSignerLoop.TickOutcome#LOTTERY_LOST}
 * and {@link MithrilSignerLoop.TickOutcome#SHADOW_ONLY} as terminal outright (H2: "a beacon handled
 * even on {@code LOTTERY_LOST}" — the same reasoning extends to a completed shadow-only comparison,
 * since re-running it costs the same expensive recompute for no new information), and additionally
 * treats <b>any</b> beacon with {@link #MAX_ATTEMPTS_BEFORE_EXHAUSTED} or more recorded attempts as
 * terminal regardless of its last outcome (REVIEW M8: "≤3 attempts ... then stop for that beacon" —
 * the "exhausted retries" case {@link BeaconLedger#handled}'s javadoc names explicitly).
 */
public final class FileBeaconLedger implements BeaconLedger {

  private static final System.Logger LOG = System.getLogger(FileBeaconLedger.class.getName());
  private static final String LOG_FILE_NAME = "entries.log";
  private static final String FIELD_SEPARATOR = " ";

  /**
   * REVIEW M8: "≤3 attempts with backoff per (type, beacon), then stop for that beacon".
   *
   * <p><b>REVIEW round-4 (Low) — only genuine submission attempts may count here.</b> {@link
   * #record} must only be called by a caller (S2) for an outcome that represents an actual
   * submission attempt that errored or came back 5xx — never for a not-ready tick outcome such as
   * {@code *_UNAVAILABLE}, a not-yet-eligible lottery result, or "no open message right now". A
   * beacon with a long open window (upstream @ 3f6cb73f, {@code
   * mithril-common/src/entities/signed_entity_type.rs:146-154}: CSD 1800 s, MSD 3600 s) must not be
   * exhausted by three quick not-ready ticks before it ever had a real chance to submit.
   */
  public static final int MAX_ATTEMPTS_BEFORE_EXHAUSTED = 3;

  /** See the class javadoc "Terminal classification" section. */
  private static final Set<MithrilSignerLoop.TickOutcome> TERMINAL_OUTCOMES =
      EnumSet.of(
          MithrilSignerLoop.TickOutcome.SIGNED,
          MithrilSignerLoop.TickOutcome.ALREADY_SIGNED,
          MithrilSignerLoop.TickOutcome.LOTTERY_LOST,
          MithrilSignerLoop.TickOutcome.SHADOW_ONLY);

  /** Entries whose beacon epoch is below {@code newest - (KEEP_EPOCHS - 1)} are compacted away. */
  static final int KEEP_EPOCHS = 2;

  /** Records appended between automatic compactions (about a week of CTx beacons). */
  static final int DEFAULT_COMPACT_EVERY_RECORDS = 1024;

  /** {@code epoch} is {@link Long#MAX_VALUE} for a key that is not a parsable beacon (kept). */
  private record Entry(
      SignedEntityKind kind,
      String beaconKey,
      MithrilSignerLoop.TickOutcome outcome,
      int attempt,
      long epoch) {}

  private final Path logFile;
  private final Object writeLock = new Object();
  private final ConcurrentHashMap<String, Entry> state = new ConcurrentHashMap<>();
  private final int compactEveryRecords;
  private long newestEpoch = Long.MIN_VALUE; // guarded by writeLock (and the constructor)
  private int recordsSinceCompaction; // guarded by writeLock (and the constructor)
  private int loadedRows; // non-blank rows replayed by load(); constructor only

  /**
   * Open (creating if absent) the ledger persisted under {@code ledgerDir} (plan §4 I1: {@code
   * <db>/mithril/ledger}), replaying any existing log into memory.
   */
  public FileBeaconLedger(Path ledgerDir) {
    this(ledgerDir, DEFAULT_COMPACT_EVERY_RECORDS);
  }

  /** Package-visible so tests can compact after a handful of records. */
  FileBeaconLedger(Path ledgerDir, int compactEveryRecords) {
    if (compactEveryRecords < 1) {
      throw new IllegalArgumentException("compactEveryRecords must be >= 1");
    }
    this.compactEveryRecords = compactEveryRecords;
    this.logFile = ledgerDir.resolve(LOG_FILE_NAME);
    try {
      Files.createDirectories(ledgerDir);
      try {
        load();
      } catch (IllegalStateException | CharacterCodingException e) {
        // Corrupt beyond a torn tail: keep the evidence, start empty, never stop the node booting
        // (plan section 2 decision 5).
        state.clear();
        newestEpoch = Long.MIN_VALUE;
        CorruptFiles.quarantine(LOG, logFile, e);
        recordsSinceCompaction = 0;
      }
      // outside the quarantine try: a compaction fault must never quarantine a healthy log
      compactIfLoadedLogIsLong();
    } catch (IOException e) {
      throw new UncheckedIOException(
          "failed to initialise the Mithril beacon ledger at " + ledgerDir, e);
    }
  }

  /**
   * The record counter restarts with the process, so a node restarted more often than it records
   * {@code compactEveryRecords} rows would never compact (about 700 CTx rows an epoch). A log that
   * loads with that many rows is compacted once here. A failure only leaves the log longer.
   */
  private void compactIfLoadedLogIsLong() {
    if (loadedRows < compactEveryRecords || newestEpoch == Long.MIN_VALUE) {
      return;
    }
    synchronized (writeLock) {
      try {
        compactLocked(newestEpoch);
      } catch (IOException | RuntimeException e) {
        LOG.log(Level.WARNING, "mithril: beacon ledger compaction at load failed: " + e);
      }
    }
  }

  /**
   * Drops every entry whose beacon epoch is below {@code currentEpoch - (KEEP_EPOCHS - 1)} (about
   * two epochs are kept) and rewrites the log atomically. Entries whose key is not a parsable
   * beacon are kept. A compacted beacon reads as never recorded; it is long past its open window.
   */
  void compact(long currentEpoch) {
    synchronized (writeLock) {
      try {
        compactLocked(currentEpoch);
      } catch (IOException e) {
        throw new UncheckedIOException(
            "failed to compact the Mithril beacon ledger at " + logFile, e);
      }
    }
  }

  private void compactLocked(long currentEpoch) throws IOException {
    long keepFrom = currentEpoch - (KEEP_EPOCHS - 1);
    List<Entry> kept =
        state.values().stream()
            .filter(e -> e.epoch() >= keepFrom)
            .sorted(
                java.util.Comparator.comparing((Entry e) -> e.kind().wireTag())
                    .thenComparing(Entry::beaconKey))
            .toList();
    StringBuilder rebuilt = new StringBuilder();
    for (Entry e : kept) {
      rebuilt.append(formatLine(e.kind(), e.beaconKey(), e.outcome(), e.attempt()));
    }
    replaceLogFile(rebuilt);
    state.values().removeIf(e -> e.epoch() < keepFrom);
    recordsSinceCompaction = 0;
  }

  private void load() throws IOException {
    if (!Files.exists(logFile)) {
      return;
    }
    String raw = Files.readString(logFile, StandardCharsets.UTF_8);
    if (raw.isEmpty()) {
      return;
    }
    // REVIEW round-3 (blocking #1): readAllLines (below) cannot tell "a complete line followed by
    // its separator" from "a complete line whose separator was never written" -- both produce the
    // same final list entry. Checking the raw bytes is the only way to know which one this is.
    boolean lastLineUnterminated = !raw.endsWith(System.lineSeparator());
    List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
    boolean lastLineKept = false;
    loadedRows = (int) lines.stream().filter(l -> !l.isBlank()).count();
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i);
      boolean isLastLine = i == lines.size() - 1;
      if (line.isBlank()) {
        continue;
      }
      try {
        applyLine(line);
        lastLineKept = isLastLine;
      } catch (RuntimeException e) {
        if (isLastLine) {
          LOG.log(
              Level.WARNING,
              "mithril: discarding a truncated final beacon-ledger line (crash mid-write): "
                  + e.getMessage());
          truncateTornTail(lines, i);
        } else {
          throw new IllegalStateException(
              "corrupt Mithril beacon ledger at " + logFile + " line " + (i + 1) + ": " + line, e);
        }
      }
    }
    if (lastLineKept && lastLineUnterminated) {
      // The last line parsed and was applied above, so it is real data, not a torn fragment -- only
      // its trailing separator byte was lost to a crash. Repair the file now (append just the
      // missing separator) rather than discarding the record: see the class javadoc "Recovery"
      // section's round-3 paragraph.
      LOG.log(
          Level.WARNING,
          "mithril: a beacon-ledger line was missing its trailing separator (crash mid-write after"
              + " the content, before the separator byte); terminating it rather than discarding"
              + " it, since it parsed successfully: "
              + lines.get(lines.size() - 1));
      terminateLastLine();
    }
  }

  /**
   * Append just the missing {@link System#lineSeparator()} to {@link #logFile} — see {@link
   * #load}'s round-3 repair path. This never rewrites the line's own bytes, only appends after
   * them, so it is safe even though the line it terminates was already applied to {@link #state}.
   */
  private void terminateLastLine() throws IOException {
    synchronized (writeLock) {
      Files.write(
          logFile,
          System.lineSeparator().getBytes(StandardCharsets.UTF_8),
          StandardOpenOption.APPEND,
          StandardOpenOption.DSYNC);
    }
  }

  /**
   * Rewrite {@link #logFile} to drop its unparsable final line at {@code lines.get(tornIndex)}
   * (REVIEW round-2: see the class javadoc "Recovery" section for why leaving it in place corrupts
   * or silently loses the very next record). Every surviving line at index {@code < tornIndex} was
   * originally written by {@link #appendLine}, which always terminates a line with {@link
   * System#lineSeparator()}, so reconstructing with the same separator reproduces those lines'
   * original bytes exactly — this never rewrites anything but the torn tail itself.
   *
   * <p><b>REVIEW round-4 (Low) — written via a temp file + atomic move, not in place.</b> The
   * previous {@link StandardOpenOption#TRUNCATE_EXISTING} write rewrote {@link #logFile} in place:
   * a crash between the truncate and the completed write would lose the <b>whole</b> ledger (every
   * handled beacon forgotten — tolerated by the aggregator's insert-or-replace + 410, but
   * needless). Writing the rebuilt content to a sibling {@code .tmp} file (still {@link
   * StandardOpenOption#DSYNC}) and {@linkplain Files#move atomically} renaming it over {@link
   * #logFile} means every instant has either the old, fully-intact file or the new, fully-written
   * one — never a partial truncate.
   */
  private void truncateTornTail(List<String> lines, int tornIndex) throws IOException {
    StringBuilder rebuilt = new StringBuilder();
    for (int i = 0; i < tornIndex; i++) {
      rebuilt.append(lines.get(i)).append(System.lineSeparator());
    }
    replaceLogFile(rebuilt);
  }

  /**
   * Atomically replaces the log with {@code content}: temp file (DSYNC), rename, directory sync.
   */
  private void replaceLogFile(CharSequence content) throws IOException {
    synchronized (writeLock) {
      Path tmp = logFile.resolveSibling(LOG_FILE_NAME + ".tmp");
      Files.writeString(
          tmp,
          content,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE,
          StandardOpenOption.DSYNC);
      Files.move(tmp, logFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      // Makes the rename durable (as TxRangeRootStoreFile and BackfillCursor do): without it a
      // power loss could bring back the pre-compaction file.
      TxRangeRootStoreFile.fsyncDirectory(logFile.toAbsolutePath().getParent());
    }
  }

  private void applyLine(String line) {
    String[] fields = line.split(FIELD_SEPARATOR, 4);
    if (fields.length != 4) {
      throw new IllegalArgumentException("expected 4 fields, got " + fields.length);
    }
    SignedEntityKind kind =
        SignedEntityKind.fromWireTag(fields[0])
            .orElseThrow(() -> new IllegalArgumentException("unknown entity kind: " + fields[0]));
    MithrilSignerLoop.TickOutcome outcome = MithrilSignerLoop.TickOutcome.valueOf(fields[1]);
    int attempt = Integer.parseInt(fields[2]);
    String beaconKey = new String(Base64.getDecoder().decode(fields[3]), StandardCharsets.UTF_8);
    // REVIEW round-4 (Low): java.util.Base64.getDecoder() does not require padding, so a crash that
    // tears the write mid-base64 (inside the beaconKey field, not at a line-separator boundary) can
    // still decode cleanly whenever the surviving prefix's length is not congruent to 1 mod 4 --
    // producing a shorter, never-matching beaconKey (e.g. a prefix of
    // {"CardanoTransactions":[659,14022599]} missing its closing bracket/brace). Without this check
    // such a fragment parses as a syntactically valid line and is kept (or, if its trailing
    // separator was lost too, REPAIRED and kept forever) even though it can never match a real
    // beacon again -- a phantom row. A beaconKey must round-trip through the exact inverse of every
    // Beacon variant's entityTypeJson(): valid JSON that Beacon#parse recognises. A torn fragment
    // fails one of the two (DiagnosticsJson#parse throws on the incomplete JSON, or -- for a
    // fragment that happens to still be syntactically valid JSON -- Beacon#parse returns empty),
    // and either way this throws, so the caller's existing last-line handling (load()) treats it
    // exactly like any other torn fragment: truncated, not repaired.
    Beacon beacon =
        Beacon.parse(DiagnosticsJson.parse(beaconKey))
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "beaconKey does not round-trip through Beacon.parse: " + beaconKey));
    long epoch = epochOf(beacon);
    newestEpoch = Math.max(newestEpoch, epoch);
    state.put(stateKey(kind, beaconKey), new Entry(kind, beaconKey, outcome, attempt, epoch));
  }

  private static long epochOf(Beacon beacon) {
    return switch (beacon) {
      case Beacon.MithrilStakeDistribution b -> b.epoch();
      case Beacon.CardanoStakeDistribution b -> b.epoch();
      case Beacon.CardanoDatabase b -> b.epoch();
      case Beacon.CardanoTransactions b -> b.epoch();
    };
  }

  /** The beacon's epoch, or {@link Long#MAX_VALUE} (never compacted) for an unparsable key. */
  private static long epochOfKey(String beaconKey) {
    try {
      return Beacon.parse(DiagnosticsJson.parse(beaconKey))
          .map(FileBeaconLedger::epochOf)
          .orElse(Long.MAX_VALUE);
    } catch (RuntimeException e) {
      return Long.MAX_VALUE;
    }
  }

  private static String stateKey(SignedEntityKind kind, String beaconKey) {
    // \0 cannot appear in either the wire tag (a fixed enum literal) or beaconKey (JSON text), so
    // this cannot collide the way a plain concatenation could (e.g. "AB"+"C" vs "A"+"BC").
    return kind.wireTag() + "\u0000" + beaconKey;
  }

  @Override
  public boolean handled(SignedEntityKind kind, String beaconKey) {
    Entry e = state.get(stateKey(kind, beaconKey));
    if (e == null) {
      return false;
    }
    return TERMINAL_OUTCOMES.contains(e.outcome()) || e.attempt() >= MAX_ATTEMPTS_BEFORE_EXHAUSTED;
  }

  @Override
  public void record(
      SignedEntityKind kind, String beaconKey, MithrilSignerLoop.TickOutcome outcome, int attempt) {
    if (kind == null || beaconKey == null || outcome == null) {
      throw new IllegalArgumentException("kind, beaconKey and outcome must be non-null");
    }
    if (attempt < 1) {
      throw new IllegalArgumentException("attempt must be >= 1, got " + attempt);
    }
    // REVIEW round-4 (Medium) / plan §8 item 7 ("the ledger's record() is one critical section"):
    // the existing-check, the file append and the in-memory state.put must all happen under the
    // SAME lock. Previously only appendLine's own body was synchronized; two concurrent record()
    // calls for the same (kind, beaconKey) could both pass the handled()-check below, append in one
    // order and state.put in the other, leaving the map holding a non-terminal/lower-attempt entry
    // even though the file's last line for this key is terminal -- handled() would then wrongly
    // answer false until the next restart (reload from the file self-corrects, but the live process
    // would permit a redundant re-attempt/POST meanwhile). synchronized is reentrant, so
    // appendLine's own inner synchronized(writeLock) is unaffected by nesting inside this one.
    synchronized (writeLock) {
      String key = stateKey(kind, beaconKey);
      Entry existing = state.get(key);
      if (existing != null && handled(kind, beaconKey)) {
        // Idempotent per the interface's javadoc: never un-handle an already-terminal beacon.
        LOG.log(
            Level.DEBUG,
            "mithril: beacon ledger ignoring record("
                + outcome
                + ") after a terminal outcome for "
                + key);
        return;
      }
      appendLine(kind, beaconKey, outcome, attempt);
      long epoch = epochOfKey(beaconKey);
      state.put(key, new Entry(kind, beaconKey, outcome, attempt, epoch));
      if (epoch != Long.MAX_VALUE) {
        newestEpoch = Math.max(newestEpoch, epoch);
      }
      if (++recordsSinceCompaction >= compactEveryRecords && newestEpoch != Long.MIN_VALUE) {
        try {
          compactLocked(newestEpoch);
        } catch (IOException e) {
          // The record above is already durable; a failed compaction only leaves the log longer.
          LOG.log(Level.WARNING, "mithril: beacon ledger compaction failed: " + e);
        }
      }
    }
  }

  private static String formatLine(
      SignedEntityKind kind, String beaconKey, MithrilSignerLoop.TickOutcome outcome, int attempt) {
    return kind.wireTag()
        + FIELD_SEPARATOR
        + outcome.name()
        + FIELD_SEPARATOR
        + attempt
        + FIELD_SEPARATOR
        + Base64.getEncoder().encodeToString(beaconKey.getBytes(StandardCharsets.UTF_8))
        + System.lineSeparator();
  }

  private void appendLine(
      SignedEntityKind kind, String beaconKey, MithrilSignerLoop.TickOutcome outcome, int attempt) {
    String line = formatLine(kind, beaconKey, outcome, attempt);
    // Called only from inside record()'s synchronized(writeLock) block -- synchronized is
    // reentrant, so this re-acquisition is free, and every writer of logFile (this, plus load()'s
    // own terminateLastLine/truncateTornTail repairs, each independently synchronized on the same
    // lock) is serialized through the one lock.
    synchronized (writeLock) {
      // REVIEW round-2: DSYNC forces this write to the storage device before the call returns, so
      // "survives restart" (the class javadoc / plan §5 MW1 gate) holds across a power loss too,
      // not only a clean process restart — a plain APPEND write can sit in the OS page cache
      // arbitrarily long otherwise.
      try (OutputStream out =
          Files.newOutputStream(
              logFile,
              StandardOpenOption.CREATE,
              StandardOpenOption.APPEND,
              StandardOpenOption.DSYNC)) {
        out.write(line.getBytes(StandardCharsets.UTF_8));
      } catch (IOException e) {
        throw new UncheckedIOException(
            "failed to append to the Mithril beacon ledger at " + logFile, e);
      }
    }
  }

  @Override
  public int attempts(SignedEntityKind kind, String beaconKey) {
    Entry e = state.get(stateKey(kind, beaconKey));
    return e == null ? 0 : e.attempt();
  }
}
