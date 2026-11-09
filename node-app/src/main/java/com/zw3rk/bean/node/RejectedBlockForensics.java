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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.ValidationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * WS64: wedge forensics for a block the follow path REJECTED (an enforced {@link
 * com.zw3rk.bean.ledger.conway.MonitoredRule}, a baseline phase-1 rule, phase-2, L-SDH script
 * integrity, or a header rule — {@link NodeFollower#recordBlockRejection}).
 *
 * <p>Before this, a block-path rejection reached the follow loop's generic {@code catch
 * (RuntimeException disconnect)} indistinguishable from an ordinary network drop: one opaque
 * "connection ended ... reconnecting" line, no saved evidence, no counter, and — because the
 * follower simply reconnects and re-fetches the same point — a canonical block bean wrongly refuses
 * (the #156 wedge class) retried silently, forever, with nothing for an operator to grep for. This
 * class is the single place that recognises such a rejection and turns it into:
 *
 * <ul>
 *   <li>item 1 — ONE structured WARNING log line naming the cause, its kill-switch, the block (hash
 *       + slot + era) and the rule's own declared-vs-computed detail;
 *   <li>item 2 — a bounded on-disk capture of the raw block + a small public-data JSON under {@code
 *       <dbDir>/rejected-blocks/} (last {@link #DEFAULT_MAX_SAVED_BLOCKS}, capped at {@link
 *       #DEFAULT_MAX_TOTAL_BYTES} total — see {@link #save});
 *   <li>item 3 — a rate limit ({@link #onRejected(Rejection)}) so a wedge (the same block retried
 *       every reconnect) logs the full line ONCE and a short "repeated N time(s)" line afterwards,
 *       instead of spamming the identical detail on every reconnect forever;
 *   <li>item 4 — a per-cause counter ({@link #rejectionCountsByCause()}), read by {@code /metrics}
 *       next to the existing multi-peer gate counters (see {@code MetricsServer.RejectionGauges}).
 * </ul>
 */
final class RejectedBlockForensics {

  private static final System.Logger LOG = System.getLogger(RejectedBlockForensics.class.getName());
  private static final HexFormat HEX = HexFormat.of();

  /** WS64: the cause bucket for a header (CONS-1) rejection — never a {@code MonitoredRule}. */
  static final String HEADER_CAUSE = "HEADER";

  /**
   * WS64 item 2: keep at most this many saved rejections — oldest first, both the {@code .block}
   * and its paired {@code .json} sidecar count as one unit. A wedge that keeps retrying the same
   * block is not bounded by this alone — see the item-3 rate limit, which stops it from even
   * reaching {@link #save} a second time.
   */
  static final int DEFAULT_MAX_SAVED_BLOCKS = 50;

  /** WS64 item 2: also cap the directory's total bytes, independent of the count above. */
  static final long DEFAULT_MAX_TOTAL_BYTES = 256L * 1024 * 1024; // 256 MiB

  private final Path dir;
  private final int maxSavedBlocks;
  private final long maxTotalBytes;

  /**
   * WS64 item 3: times each block hash has been rejected this process — keyed by the lower-case hex
   * header hash, never reset (the whole point is to stop a permanent wedge from spamming the log on
   * every reconnect, for as long as the follower keeps retrying the same point).
   */
  private final java.util.Map<String, Long> rejectionCountByBlock =
      java.util.Collections.synchronizedMap(
          new java.util.LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(java.util.Map.Entry<String, Long> eldest) {
              return size() > MAX_TRACKED_BLOCK_HASHES;
            }
          });

  /**
   * ZD162: the per-hash counter is keyed on remote-supplied hashes, so it is an LRU bounded at this
   * many entries. Evicting a hash only means a much later re-sighting logs its full line (and
   * saves) once more; the per-cause totals are unaffected.
   */
  static final int MAX_TRACKED_BLOCK_HASHES = 4_096;

  /**
   * WS64 item 4: total rejections per cause this process — every sighting counts (first AND
   * repeat), unlike the on-disk capture, because an alert on "block-path rejections are happening"
   * should keep climbing for as long as a wedge is stuck, not freeze at 1. Keyed by the same cause
   * strings {@link Rejection#cause()} carries (a {@code MonitoredRule} name, {@link
   * com.zw3rk.bean.ledger.conway.LedgerValidator#SCRIPT_INTEGRITY_CAUSE}, {@link
   * BlockValidator#PHASE1_BASELINE_CAUSE}, {@link BlockValidator#PHASE2_CAUSE}, or {@link
   * #HEADER_CAUSE}).
   */
  private final java.util.Map<String, Long> rejectionsByCause = new ConcurrentHashMap<>();

  /** No saving — item 1 behaviour, kept for the pure-logging tests. */
  RejectedBlockForensics() {
    this(null, 0, 0);
  }

  /**
   * @param dbDir the node's per-network state root (honours {@code --db-dir}; {@code db/<net>} by
   *     default — see {@code FollowParams#dumpDir}). The capture lives at {@code
   *     <dbDir>/rejected-blocks/}, which {@code /db/} already gitignores at the repo root.
   */
  RejectedBlockForensics(Path dbDir) {
    this(dbDir, DEFAULT_MAX_SAVED_BLOCKS, DEFAULT_MAX_TOTAL_BYTES);
  }

  RejectedBlockForensics(Path dbDir, int maxSavedBlocks, long maxTotalBytes) {
    this.dir = dbDir == null ? null : dbDir.resolve("rejected-blocks");
    this.maxSavedBlocks = maxSavedBlocks;
    this.maxTotalBytes = maxTotalBytes;
  }

  /** The bounded capture directory, or empty when this instance never saves (the no-arg ctor). */
  Optional<Path> directory() {
    return Optional.ofNullable(dir);
  }

  /**
   * One block-path rejection, already resolved to its cause and kill-switch by the caller (see
   * {@link NodeFollower#recordBlockRejection}) — this class renders and records it, it does not
   * classify it.
   *
   * @param cause a {@link com.zw3rk.bean.ledger.conway.MonitoredRule#name()}, {@link
   *     com.zw3rk.bean.ledger.conway.LedgerValidator#SCRIPT_INTEGRITY_CAUSE}, {@link
   *     BlockValidator#PHASE1_BASELINE_CAUSE}, {@link BlockValidator#PHASE2_CAUSE}, or {@link
   *     #HEADER_CAUSE}
   * @param killSwitchProperty the {@code -D} property that alone governs {@code cause}, or empty
   *     when only {@link BlockValidator#GENERAL_KILL_SWITCH} does
   * @param blockHash the rejected block's header hash
   * @param slot the rejected block's slot
   * @param era the rejected block's era name, or {@code "UNKNOWN"}
   * @param detail the rule's own message — already carries the offending tx id and the
   *     declared-vs-computed values for every rule surveyed (WS64 extended the one exception that
   *     did not: the generic phase-1 "fails at slot N" wrapper — see {@code BlockValidator#check})
   */
  record Rejection(
      String cause,
      Optional<String> killSwitchProperty,
      byte[] blockHash,
      long slot,
      String era,
      String detail) {}

  /**
   * WS64 item 3: log {@code r} — the FULL structured line the first time this block hash is
   * rejected, a short "repeated N time(s)" line every time after. Returns whether this was the
   * first sighting (the save gate for the {@link #onRejected(Rejection, byte[], String)} overload:
   * a wedge retries the SAME bytes on every reconnect, so re-saving/re-pruning on every repeat
   * would be pure overhead for no new information).
   */
  private boolean logRateLimited(Rejection r) {
    rejectionsByCause.merge(r.cause(), 1L, Long::sum); // item 4 — every sighting, first or repeat
    long seen = rejectionCountByBlock.merge(HEX.formatHex(r.blockHash()), 1L, Long::sum);
    if (seen == 1L) {
      LOG.log(System.Logger.Level.WARNING, formatRejectionLine(r));
      return true;
    }
    LOG.log(System.Logger.Level.WARNING, formatRepeatLine(r, seen));
    return false;
  }

  /** Times {@code blockHash} has been rejected this process (0 if never). Test seam for item 3. */
  long rejectionCount(byte[] blockHash) {
    return rejectionCountByBlock.getOrDefault(HEX.formatHex(blockHash), 0L);
  }

  /**
   * WS64 item 4: a snapshot of total rejections per cause this process, for {@code
   * MetricsServer.RejectionGauges}. Never {@code null}; empty before the first rejection.
   */
  java.util.Map<String, Long> rejectionCountsByCause() {
    return java.util.Map.copyOf(rejectionsByCause);
  }

  /** Log the rate-limited rejection line for {@code r}. No save (the no-arg constructor). */
  void onRejected(Rejection r) {
    logRateLimited(r);
  }

  /**
   * WS64 item 2: as {@link #onRejected(Rejection)}, also saving {@code rawBlock} and {@code
   * stateJson} into the bounded capture directory on the FIRST sighting of this block hash — a
   * no-op when this instance was built with the no-arg constructor, when {@code rawBlock} is {@code
   * null} (e.g. a header rejection, which has no decoded block to save), or (item 3) when this
   * block hash was already captured by an earlier rejection.
   *
   * @param stateJson a small JSON object of the PUBLIC chain-derived values the rule read (see
   *     {@link #stateJsonFor}) — never a key, a wallet, or anything else {@code make policy-check}
   *     would flag; {@code null} to write only the raw block
   */
  void onRejected(Rejection r, byte[] rawBlock, String stateJson) {
    boolean firstSighting = logRateLimited(r);
    if (firstSighting && dir != null && rawBlock != null) {
      save(r, rawBlock, stateJson);
    }
  }

  /**
   * WS64 item 2: the public-data JSON sidecar for a rejection — the rule's own structured error
   * ({@link ValidationException#structuredError()}), when there is one, serialised generically by
   * its record components (treasury/pool-id/VRF-key-hash/stake-key-hash/withdrawal-amount fields —
   * every {@code ConwayApplyTxErr} this validator can throw on the block path is already exactly
   * the "declared vs computed"/"resolved" PUBLIC ledger values the rule read; none of them is, or
   * can resolve to, a secret — this validator never sees a private key). A rejection with no
   * structured form (a baseline phase-1 rule, or a header rejection) yields an empty object rather
   * than nothing, so the sidecar's absence is never ambiguous with "nothing to report".
   */
  static String stateJsonFor(RejectedBlockForensics.Rejection r, RuntimeException rejected) {
    StringBuilder b = new StringBuilder();
    b.append("{\"cause\":\"").append(escape(r.cause())).append('"');
    b.append(",\"slot\":").append(r.slot());
    b.append(",\"era\":\"").append(escape(r.era())).append('"');
    b.append(",\"blockHash\":\"").append(HEX.formatHex(r.blockHash())).append('"');
    b.append(",\"structuredError\":");
    if (rejected instanceof ValidationException ve && ve.structuredError().isPresent()) {
      writeJson(b, ve.structuredError().get());
    } else {
      b.append("null");
    }
    b.append('}');
    return b.toString();
  }

  /** Generic, reflective record → JSON. See {@link #stateJsonFor} for why this is always public. */
  private static void writeJson(StringBuilder b, Object value) {
    switch (value) {
      case null -> b.append("null");
      case byte[] bytes -> b.append('"').append(HEX.formatHex(bytes)).append('"');
      case String s -> b.append('"').append(escape(s)).append('"');
      case Boolean bo -> b.append(bo);
      case Long l -> b.append(l);
      case Integer i -> b.append(i);
      case Enum<?> e -> b.append('"').append(e.name()).append('"');
      case List<?> list -> {
        b.append('[');
        for (int i = 0; i < list.size(); i++) {
          if (i > 0) {
            b.append(',');
          }
          writeJson(b, list.get(i));
        }
        b.append(']');
      }
      case Record record -> {
        b.append("{\"type\":\"").append(record.getClass().getSimpleName()).append('"');
        for (var component : record.getClass().getRecordComponents()) {
          b.append(",\"").append(component.getName()).append("\":");
          try {
            writeJson(b, component.getAccessor().invoke(record));
          } catch (ReflectiveOperationException unreadable) {
            b.append("null");
          }
        }
        b.append('}');
      }
      default -> b.append('"').append(escape(String.valueOf(value))).append('"');
    }
  }

  private static String escape(String s) {
    return s.replace("\\", "\\\\").replace("\"", "\\\"");
  }

  /**
   * WS64 item 2: save {@code rawBlock} + {@code stateJson} under {@link #dir}, then enforce both
   * bounds (count and total bytes) by deleting the oldest capture(s) first. Synchronized: the
   * follow loop is single-threaded per connection, but a save racing a prune of its own making (two
   * rejections back to back) must not interleave.
   */
  private synchronized void save(Rejection r, byte[] rawBlock, String stateJson) {
    String base = r.slot() + "-" + HEX.formatHex(r.blockHash());
    Path blockFile = dir.resolve(base + ".block");
    Path jsonFile = dir.resolve(base + ".json");
    try {
      Files.createDirectories(dir);
      Files.write(blockFile, rawBlock);
      if (stateJson != null) {
        Files.writeString(jsonFile, stateJson);
      }
      prune();
    } catch (IOException failed) {
      // Diagnostics only — never let a save failure mask the original rejection, but don't swallow
      // it silently either (CLEAN-3 took the same stance for the corrupt-block dump).
      LOG.log(System.Logger.Level.WARNING, "failed to save rejected block " + base, failed);
    }
  }

  /**
   * Enforce {@link #maxSavedBlocks} and {@link #maxTotalBytes} over {@link #dir}, oldest {@code
   * .block} (by last-modified time) first. Its paired {@code .json} sidecar, if any, is deleted
   * with it. Best-effort: a file another process already removed is skipped, not an error.
   */
  private void prune() throws IOException {
    List<Path> blocks;
    try (Stream<Path> listing = Files.list(dir)) {
      blocks =
          listing
              .filter(p -> p.getFileName().toString().endsWith(".block"))
              .sorted(Comparator.comparing(RejectedBlockForensics::lastModifiedOrEpoch))
              .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }
    long total = directoryBytes();
    int count = blocks.size();
    for (Path block : blocks) {
      if (count <= maxSavedBlocks && total <= maxTotalBytes) {
        break;
      }
      long freed = sizeOf(block);
      Path json = sibling(block, ".json");
      freed += sizeOf(json);
      deleteQuietly(block);
      deleteQuietly(json);
      count--;
      total -= freed;
    }
  }

  private long directoryBytes() throws IOException {
    try (Stream<Path> listing = Files.list(dir)) {
      return listing.mapToLong(RejectedBlockForensics::sizeOf).sum();
    }
  }

  private static Path sibling(Path block, String suffix) {
    String name = block.getFileName().toString();
    return block.resolveSibling(name.substring(0, name.length() - ".block".length()) + suffix);
  }

  private static long sizeOf(Path p) {
    try {
      return Files.size(p);
    } catch (IOException notThere) {
      return 0L;
    }
  }

  private static java.nio.file.attribute.FileTime lastModifiedOrEpoch(Path p) {
    try {
      return Files.getLastModifiedTime(p);
    } catch (IOException notThere) {
      return java.nio.file.attribute.FileTime.fromMillis(0L);
    }
  }

  private static void deleteQuietly(Path p) {
    try {
      Files.deleteIfExists(p);
    } catch (IOException ignored) {
      // best-effort pruning — a file already gone (or a transient FS error) is not fatal here
    }
  }

  /**
   * Pure line formatter (the test seam — {@code RejectedBlockForensicsTest} asserts on this
   * directly rather than intercepting {@link System.Logger} output).
   */
  static String formatRejectionLine(Rejection r) {
    String killSwitch =
        r.killSwitchProperty()
            .map(p -> "-D" + p + "=true, or the general " + BlockValidator.GENERAL_KILL_SWITCH)
            .orElse(BlockValidator.GENERAL_KILL_SWITCH);
    return "⛔ REJECT cause="
        + r.cause()
        + " block="
        + HEX.formatHex(r.blockHash())
        + " slot="
        + r.slot()
        + " era="
        + r.era()
        + " kill-switch="
        + killSwitch
        + " detail=\""
        + r.detail()
        + "\"";
  }

  /**
   * WS64 item 3: the short line for the {@code seen}-th (seen &gt; 1) rejection of the same block
   * hash — enough to confirm the wedge is still stuck and on which block, without repeating the
   * full detail that already went to the log (and, when captured, to disk) on the first sighting.
   */
  static String formatRepeatLine(Rejection r, long seen) {
    return "⛔ REJECT block="
        + HEX.formatHex(r.blockHash())
        + " slot="
        + r.slot()
        + " cause="
        + r.cause()
        + " repeated "
        + seen
        + " time(s) — see the first REJECT line above for the full detail";
  }
}
