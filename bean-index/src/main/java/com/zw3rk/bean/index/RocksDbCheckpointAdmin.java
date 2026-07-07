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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.http.HttpReply;
import com.zw3rk.bean.index.http.HttpRoute;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The node-side <b>RocksDB checkpoint trigger</b> (ADR-0039 §5.2, the frozen-tip diff path). Only
 * the live serving node can freeze a checkpoint at the store's <em>current, consistent</em> tip: it
 * holds RocksDB's exclusive single-writer lock (ADR-0037 §Forces), and only the live primary handle
 * can flush the memtable and snapshot atomically under the write monitor. A {@code openAsSecondary}
 * / {@code openReadOnly} export follower <em>can</em> call {@link
 * org.rocksdb.Checkpoint#createCheckpoint} in {@code rocksdbjni:10.10.1}, but its snapshot is
 * <b>flush-bounded</b> (a secondary only sees the primary's last flushed manifest — the unflushed
 * tip is invisible) or races primary compaction file-deletion (read-only), so it cannot freeze a
 * comparable tip — verified by {@code RocksDbCheckpointTriggerTest}. So the running {@code
 * BeanIndexMain} exposes this small admin hook: it snapshots the store to a fresh, dedicated subdir
 * of {@code baseDir}, and the offline export then opens that checkpoint dir read-only ({@code
 * --rocksdb-read-mode=checkpoint --rocksdb-checkpoint-dir=<dir>}) to diff byte-for-byte against the
 * LSM at the same frozen tip.
 *
 * <p>Guarded to be safe on a live writer:
 *
 * <ul>
 *   <li><b>read-only snapshot</b> — {@link RocksDbIndex#checkpoint} only reads + hard-links the
 *       store's SSTs; it never mutates the index.
 *   <li><b>bounded / single-flight</b> — an {@link AtomicBoolean} rejects a concurrent trigger with
 *       {@code 409}, so a stampede of admin calls cannot pile up flushes on the serving node.
 *   <li><b>dedicated snapshot dir</b> — every checkpoint lands in its own uniquely-named subdir of
 *       {@code baseDir} ({@code checkpoint-slot<slot>-<hashPrefix>-<epochMillis>}); the caller's
 *       optional {@code ?name=} is sanitized to a safe charset so it can never escape {@code
 *       baseDir}.
 *   <li><b>logged</b> — {@link RocksDbIndex#checkpoint} prints the created dir + tip.
 * </ul>
 *
 * <p>The endpoint is <b>off by default</b>; {@code BeanIndexMain} only binds it when {@code
 * --backend=rocksdb} and {@code --rocksdb-checkpoint-admin-port=<port>} are set.
 */
public final class RocksDbCheckpointAdmin {

  /** The admin route path: {@code POST} creates a checkpoint. */
  public static final String PATH = "/admin/rocksdb/checkpoint";

  private static final HexFormat HEX = HexFormat.of();

  private final RocksDbIndex index;
  private final Path baseDir;
  private final AtomicBoolean inProgress = new AtomicBoolean(false);

  public RocksDbCheckpointAdmin(RocksDbIndex index, Path baseDir) {
    this.index = Objects.requireNonNull(index, "index");
    this.baseDir = Objects.requireNonNull(baseDir, "baseDir");
  }

  /** The directory checkpoints are written under (a fresh subdir per checkpoint). */
  public Path baseDir() {
    return baseDir;
  }

  /** The outcome of a successful checkpoint: its dir and the frozen tip. */
  public record Result(Path dir, Optional<IndexPoint> tip) {}

  /** Signals a concurrent trigger while a checkpoint is already running (mapped to HTTP 409). */
  public static final class CheckpointInProgressException extends RuntimeException {
    CheckpointInProgressException() {
      super("a RocksDB checkpoint is already in progress");
    }
  }

  /**
   * Create a frozen checkpoint into a fresh dedicated subdir of {@link #baseDir}. Single-flight:
   * throws {@link CheckpointInProgressException} if another checkpoint is running. {@code name}, if
   * present, is sanitized and appended to the auto-generated dir name for traceability.
   */
  public Result create(Optional<String> name) throws IOException {
    if (!inProgress.compareAndSet(false, true)) {
      throw new CheckpointInProgressException();
    }
    try {
      Files.createDirectories(baseDir);
      Optional<IndexPoint> tip = index.tip();
      Path target = baseDir.resolve(checkpointDirName(tip, name));
      // RocksDbIndex.checkpoint flushes first + rejects a pre-existing target; the returned dir is
      // an independent, frozen store the export opens read-only.
      Path created = index.checkpoint(target);
      return new Result(created, tip);
    } finally {
      inProgress.set(false);
    }
  }

  /** The transport-agnostic admin route: {@code POST PATH} triggers a checkpoint. */
  public HttpRoute route() {
    return req -> {
      if (!PATH.equals(req.path())) {
        return HttpReply.json(404, "{\"error\":\"not found\"}");
      }
      if (!"POST".equalsIgnoreCase(req.method())) {
        return HttpReply.json(405, "{\"error\":\"use POST to trigger a checkpoint\"}");
      }
      try {
        Result result = create(req.q("name"));
        return HttpReply.json(200, resultJson(result));
      } catch (CheckpointInProgressException e) {
        return HttpReply.json(409, "{\"error\":\"checkpoint already in progress\"}");
      } catch (IOException | RuntimeException e) {
        return HttpReply.json(
            500, "{\"error\":" + jsonString(String.valueOf(e.getMessage())) + "}");
      }
    };
  }

  private static String resultJson(Result result) {
    StringBuilder sb = new StringBuilder(128);
    sb.append("{\"status\":\"created\",\"dir\":")
        .append(jsonString(result.dir().toString()))
        .append(",\"tip_slot\":")
        .append(result.tip().map(p -> Long.toString(p.slot())).orElse("null"))
        .append(",\"tip_hash\":")
        .append(result.tip().map(p -> jsonString(HEX.formatHex(p.hash()))).orElse("null"))
        .append('}');
    return sb.toString();
  }

  /**
   * A unique, dedicated dir name: {@code
   * checkpoint-slot<slot>-<hashPrefix>-<epochMillis>[-<name>]}. The millis suffix makes
   * back-to-back checkpoints collision-free; {@code name} is sanitized so a hostile {@code
   * ?name=../../etc} can never escape {@code baseDir}.
   */
  private static String checkpointDirName(Optional<IndexPoint> tip, Optional<String> name) {
    StringBuilder sb = new StringBuilder(64);
    sb.append("checkpoint-");
    if (tip.isPresent()) {
      IndexPoint point = tip.get();
      byte[] hash = point.hash();
      int prefix = Math.min(4, hash.length);
      sb.append("slot").append(point.slot()).append('-').append(HEX.formatHex(hash, 0, prefix));
    } else {
      sb.append("origin");
    }
    sb.append('-').append(Instant.now().toEpochMilli());
    name.map(RocksDbCheckpointAdmin::sanitize)
        .filter(s -> !s.isEmpty())
        .ifPresent(s -> sb.append('-').append(s));
    return sb.toString();
  }

  /** Keep only {@code [A-Za-z0-9._-]}; strips path separators / traversal so names stay in-dir. */
  private static String sanitize(String raw) {
    StringBuilder sb = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
      char c = raw.charAt(i);
      boolean ok =
          (c >= 'A' && c <= 'Z')
              || (c >= 'a' && c <= 'z')
              || (c >= '0' && c <= '9')
              || c == '.'
              || c == '_'
              || c == '-';
      if (ok) {
        sb.append(c);
      }
    }
    String s = sb.toString();
    // Reject bare dot-names that would be surprising as a subdir.
    return s.equals(".") || s.equals("..") ? "" : s;
  }

  private static String jsonString(String value) {
    StringBuilder sb = new StringBuilder(value.length() + 2);
    sb.append('"');
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    sb.append('"');
    return sb.toString();
  }
}
