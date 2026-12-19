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
package com.zw3rk.bean.network.mux;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Raw bytes a peer sent that broke a mini-protocol, kept for later analysis (OWNER 2026-12-18: "in
 * any case we log the bytes for later analysis, and save the tx as quarantined. Same for other
 * protocol-level errors."). On 2026-12-16 an undecodable tx ended the darwin-2 producer's relay tx
 * feed for 31 h and nobody could say afterwards what the tx was: the violation line carried neither
 * the cause nor the bytes.
 *
 * <p>Each item is a {@code <UTC>-<protocol>-<peer>-<sha256-12>.cbor} file holding the exact bytes
 * (cut at {@link Config#maxItemBytes}, flagged in the sidecar) and a {@code .json} sidecar: utc,
 * protocol, direction, peer, era arm, message tag, exception and cause chain, length, sha256, node
 * version, repeats. Writes run on one background thread behind a bounded queue; a full queue drops
 * the item and counts it. The same bytes again are counted against the first file (dedupe by
 * sha256), never written twice. The directory is capped by file count and bytes, evicting oldest
 * first: darwin-2 filled its disk in November 2026.
 *
 * <p>{@link #quarantine} never throws into the protocol path. Peer bytes are public chain or
 * mempool data; nothing local is written. One process-wide instance ({@link #installed()}),
 * disabled unless installed: every bean node boot installs one at {@code <db-dir>/quarantine}
 * (BootConfigStage; {@code -Dcardano.bean.quarantine.enabled=false} skips it). bean-relay, a
 * separate application, and the tests run disabled unless they install one.
 */
public final class Quarantine {

  private static final System.Logger LOG = System.getLogger(Quarantine.class.getName());
  private static final HexFormat HEX = HexFormat.of();
  private static final DateTimeFormatter FILE_UTC =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'").withZone(ZoneOffset.UTC);

  /** System property prefix of the knobs ({@link Config#fromSystemProperties}). */
  public static final String PROPERTY_PREFIX = "cardano.bean.quarantine.";

  /** At most this many bytes of an item go to the violation line and the sidecar as hex. */
  public static final int PREFIX_BYTES = 64;

  /**
   * The bounds. {@code maxQueuedBytes} caps the copies waiting for the writer, so a burst of large
   * items cannot hold {@code queueCapacity × maxItemBytes} on the heap.
   */
  public record Config(
      int maxItemBytes, int maxFiles, long maxTotalBytes, int queueCapacity, long maxQueuedBytes) {

    /** 4 MiB per item, 2000 items, 512 MiB in all, 256 queued writes holding at most 64 MiB. */
    public static final Config DEFAULTS = new Config(4 << 20, 2000, 512L << 20, 256, 64L << 20);

    /** As the canonical constructor, with the default queued-bytes budget. */
    public Config(int maxItemBytes, int maxFiles, long maxTotalBytes, int queueCapacity) {
      this(maxItemBytes, maxFiles, maxTotalBytes, queueCapacity, 64L << 20);
    }

    /**
     * The defaults, each overridden by {@code -Dcardano.bean.quarantine.maxItemBytes}, {@code
     * .maxFiles}, {@code .maxTotalBytes}, {@code .queue} and {@code .maxQueuedBytes}.
     */
    public static Config fromSystemProperties() {
      return new Config(
          (int) longProperty("maxItemBytes", DEFAULTS.maxItemBytes),
          (int) longProperty("maxFiles", DEFAULTS.maxFiles),
          longProperty("maxTotalBytes", DEFAULTS.maxTotalBytes),
          (int) longProperty("queue", DEFAULTS.queueCapacity),
          longProperty("maxQueuedBytes", DEFAULTS.maxQueuedBytes));
    }
  }

  /**
   * What broke and where. {@code eraArm} and {@code messageTag} may be null; {@code note} says when
   * the bytes are a sub-item of the message (a tx body inside {@code MsgReplyTxs}).
   */
  public record Item(
      String protocol,
      String direction,
      String peer,
      Integer eraArm,
      String messageTag,
      Throwable failure,
      String note) {}

  /**
   * Where an item went. {@code file} is null when the write was dropped; {@code pending} while the
   * writer has not written it yet (it may still be dropped by a failed write).
   */
  public record Receipt(
      Path file, String sha256, String prefixHex, int length, boolean duplicate, boolean pending) {

    /** For a log line: file (or pending/dropped), sha256, length and the hex prefix. */
    public String describe() {
      return "quarantine="
          + (file == null ? "dropped" : file + (pending ? " (pending)" : ""))
          + " sha256="
          + sha256
          + " len="
          + length
          + " prefix="
          + prefixHex;
    }
  }

  /**
   * The offending bytes riding on an exception (as a suppressed throwable) from where they are in
   * hand to the violation funnel that knows the peer. {@link #receipt} is set once quarantined.
   */
  public static final class Carrier extends RuntimeException {
    private final byte[] bytes;
    private final String note;
    private final Integer eraArm;
    private volatile Receipt receipt;

    private Carrier(byte[] bytes, String note, Integer eraArm, Receipt receipt) {
      super("offending bytes", null, false, false);
      this.bytes = bytes;
      this.note = note;
      this.eraArm = eraArm;
      this.receipt = receipt;
    }

    public byte[] bytes() {
      return bytes;
    }

    public String note() {
      return note;
    }

    public Integer eraArm() {
      return eraArm;
    }

    public Receipt receipt() {
      return receipt;
    }
  }

  /**
   * Attach {@code bytes} to {@code failure} for the violation funnel. Returns {@code failure}. A
   * throwable with suppression disabled carries nothing; that is all.
   */
  public static <T extends Throwable> T attach(
      T failure, byte[] bytes, String note, Integer eraArm) {
    if (failure != null && bytes != null) {
      failure.addSuppressed(new Carrier(bytes, note, eraArm, null));
    }
    return failure;
  }

  /** Mark {@code failure} as already quarantined, so the violation line can name the file. */
  public static <T extends Throwable> T attachReceipt(T failure, Receipt receipt) {
    if (failure != null && receipt != null) {
      failure.addSuppressed(new Carrier(null, null, null, receipt));
    }
    return failure;
  }

  /** The bytes a failure carries: on it, its suppressed throwables, or its causes. */
  public static Optional<Carrier> carried(Throwable failure) {
    Throwable t = failure;
    for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
      if (t instanceof Carrier c) {
        return Optional.of(c);
      }
      for (Throwable s : t.getSuppressed()) {
        if (s instanceof Carrier c) {
          return Optional.of(c);
        }
      }
    }
    return Optional.empty();
  }

  /**
   * Quarantine what {@code failure} carries, once: a carrier already written is not written again.
   * Returns the receipt, or empty when nothing is carried or the store is disabled.
   */
  public static Optional<Receipt> quarantineCarried(
      Throwable failure, String protocol, String direction, String peer) {
    Optional<Carrier> c = carried(failure);
    if (c.isEmpty()) {
      return Optional.empty();
    }
    Carrier carrier = c.get();
    if (carrier.receipt == null) {
      Receipt r =
          installed()
              .quarantine(
                  new Item(protocol, direction, peer, carrier.eraArm, null, failure, carrier.note),
                  carrier.bytes,
                  0,
                  carrier.bytes.length);
      carrier.receipt = r;
    }
    return Optional.ofNullable(carrier.receipt);
  }

  private static final Quarantine DISABLED = new Quarantine(null, Config.DEFAULTS, "?");

  private static volatile Quarantine installed = DISABLED;

  /** The process-wide store; disabled (writes nothing) until {@link #install}. */
  public static Quarantine installed() {
    return installed;
  }

  /** Install {@code q} process-wide; {@code null} disables. */
  public static void install(Quarantine q) {
    installed = q == null ? DISABLED : q;
  }

  /**
   * A store in {@code dir}, created on the first write; the files already there count against the
   * caps and dedupe.
   */
  public static Quarantine onDisk(Path dir, Config config, String nodeVersion) {
    return new Quarantine(dir, config, nodeVersion);
  }

  private final Path dir;
  private final Config config;
  private final String nodeVersion;
  private final BlockingQueue<Runnable> queue;
  private final Map<String, Entry> bySha12 = new ConcurrentHashMap<>();
  private final ArrayDeque<Entry> oldestFirst = new ArrayDeque<>(); // guarded by itself
  private long totalBytes; // guarded by oldestFirst
  private final Map<String, LongAdder[]> counters = new ConcurrentHashMap<>();
  private final java.util.concurrent.atomic.AtomicLong queuedBytes =
      new java.util.concurrent.atomic.AtomicLong();
  private volatile Thread worker;

  /** One stored item: its files and the sidecar fields a repeat rewrites. */
  private static final class Entry {
    final Path data;
    final Path sidecar;
    final long bytes;
    final String sidecarBase; // the JSON object without its closing brace
    long repeats;
    volatile boolean written;

    Entry(Path data, Path sidecar, long bytes, String sidecarBase) {
      this.data = data;
      this.sidecar = sidecar;
      this.bytes = bytes;
      this.sidecarBase = sidecarBase;
    }
  }

  private Quarantine(Path dir, Config config, String nodeVersion) {
    this.dir = dir;
    this.config = config;
    this.nodeVersion = nodeVersion;
    this.queue = new ArrayBlockingQueue<>(Math.max(1, config.queueCapacity()));
    if (dir != null) {
      indexExisting();
    }
  }

  /** The directory, or null when disabled. */
  public Path dir() {
    return dir;
  }

  /** The bounds in force. */
  public Config config() {
    return config;
  }

  /** Items written, by protocol. */
  public Map<String, Long> written() {
    return snapshot(0);
  }

  /** Repeats of bytes already stored, by protocol. */
  public Map<String, Long> deduped() {
    return snapshot(1);
  }

  /** Items dropped (queue full or a failed write), by protocol. */
  public Map<String, Long> dropped() {
    return snapshot(2);
  }

  /**
   * Quarantine {@code len} bytes of {@code buf} from {@code off}. Hashes the whole span, copies at
   * most {@link Config#maxItemBytes}, and hands the write to the background thread. Never throws.
   *
   * @return the receipt (file, sha256, prefix), or null when disabled
   */
  public Receipt quarantine(Item item, byte[] buf, int off, int len) {
    if (dir == null || buf == null) {
      return null;
    }
    String protocol = item.protocol() == null ? "?" : item.protocol();
    try {
      String sha = sha256(buf, off, len);
      String prefix = HEX.formatHex(buf, off, off + Math.min(len, PREFIX_BYTES));
      String sha12 = sha.substring(0, 12);
      Entry known = bySha12.get(sha12);
      if (known != null) {
        count(protocol, 1);
        offer(protocol, () -> repeat(known));
        return new Receipt(known.data, sha, prefix, len, true, !known.written);
      }
      Instant now = Instant.now();
      String base =
          FILE_UTC.format(now)
              + "-"
              + sanitise(protocol)
              + "-"
              + sanitise(item.peer())
              + "-"
              + sha12;
      Path data = dir.resolve(base + ".cbor");
      int stored = Math.min(len, Math.max(0, config.maxItemBytes()));
      byte[] copy = java.util.Arrays.copyOfRange(buf, off, off + stored);
      String sidecarBase = sidecarBase(item, now, sha, prefix, len, stored);
      Entry entry = new Entry(data, dir.resolve(base + ".json"), stored, sidecarBase);
      Entry raced = bySha12.putIfAbsent(sha12, entry);
      if (raced != null) {
        count(protocol, 1);
        return new Receipt(raced.data, sha, prefix, len, true, !raced.written);
      }
      if (queuedBytes.addAndGet(stored) > config.maxQueuedBytes()) {
        queuedBytes.addAndGet(-stored);
        count(protocol, 2);
        bySha12.remove(sha12, entry);
        return new Receipt(null, sha, prefix, len, false, false);
      }
      Runnable task =
          () -> {
            try {
              write(entry, copy, protocol, item, sha, prefix, len);
            } finally {
              queuedBytes.addAndGet(-stored);
            }
          };
      if (!offer(protocol, task)) {
        queuedBytes.addAndGet(-stored);
        bySha12.remove(sha12, entry);
        return new Receipt(null, sha, prefix, len, false, false);
      }
      return new Receipt(data, sha, prefix, len, false, true);
    } catch (RuntimeException | Error e) {
      count(protocol, 2);
      return null;
    }
  }

  private boolean offer(String protocol, Runnable task) {
    if (!queue.offer(task)) {
      count(protocol, 2);
      return false;
    }
    Thread w = worker;
    if (w == null) {
      synchronized (this) {
        if (worker == null) {
          worker = Thread.ofPlatform().daemon().name("quarantine-writer").start(this::drain);
        }
      }
    }
    return true;
  }

  private void drain() {
    while (true) {
      try {
        queue.take().run();
      } catch (InterruptedException interrupted) {
        return;
      } catch (RuntimeException | Error e) {
        // a failed write is counted where it happens; the writer keeps going
      }
    }
  }

  private void write(
      Entry entry, byte[] copy, String protocol, Item item, String sha, String prefix, int len) {
    try {
      Files.createDirectories(dir);
      atomicWrite(entry.data, copy);
      atomicWrite(entry.sidecar, (entry.sidecarBase + "}\n").getBytes(UTF_8));
      synchronized (oldestFirst) {
        oldestFirst.addLast(entry);
        totalBytes += entry.bytes;
      }
      entry.written = true;
      count(protocol, 0);
      LOG.log(
          System.Logger.Level.WARNING,
          "quarantine: "
              + protocol
              + " "
              + item.direction()
              + " "
              + item.peer()
              + " "
              + describe(item.failure())
              + " -> "
              + entry.data
              + " sha256="
              + sha
              + " len="
              + len
              + " prefix="
              + prefix);
      evict();
    } catch (IOException | RuntimeException e) {
      count(protocol, 2);
      bySha12.values().remove(entry);
      LOG.log(System.Logger.Level.WARNING, "quarantine: write to " + entry.data + " failed: " + e);
    }
  }

  private void repeat(Entry entry) {
    try {
      entry.repeats++;
      if (entry.sidecarBase == null) {
        return; // indexed from a previous run: its sidecar stays as written
      }
      String json =
          entry.sidecarBase
              + ",\"repeats\":"
              + entry.repeats
              + ",\"lastSeenUtc\":\""
              + Instant.now()
              + "\"}\n";
      if (Files.exists(entry.sidecar)) {
        atomicWrite(entry.sidecar, json.getBytes(UTF_8));
      }
    } catch (IOException | RuntimeException e) {
      // the counter already has it
    }
  }

  /** Drop oldest items until both caps hold. */
  private void evict() {
    while (true) {
      Entry victim;
      synchronized (oldestFirst) {
        if (oldestFirst.size() <= config.maxFiles() && totalBytes <= config.maxTotalBytes()) {
          return;
        }
        victim = oldestFirst.pollFirst();
        if (victim == null) {
          return;
        }
        totalBytes -= victim.bytes;
      }
      bySha12.values().remove(victim);
      try {
        Files.deleteIfExists(victim.data);
        Files.deleteIfExists(victim.sidecar);
      } catch (IOException e) {
        LOG.log(
            System.Logger.Level.WARNING, "quarantine: evicting " + victim.data + " failed: " + e);
      }
    }
  }

  /** Index the files a previous run left, oldest first by name (the names start with the UTC). */
  private void indexExisting() {
    if (!Files.isDirectory(dir)) {
      return;
    }
    try (DirectoryStream<Path> stale = Files.newDirectoryStream(dir, "*.tmp")) {
      for (Path p : stale) {
        Files.deleteIfExists(p); // a write a crash cut short
      }
    } catch (IOException | RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "quarantine: cannot sweep " + dir + ": " + e);
    }
    TreeMap<String, Path> byName = new TreeMap<>();
    try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.cbor")) {
      for (Path p : files) {
        byName.put(p.getFileName().toString(), p);
      }
    } catch (IOException e) {
      LOG.log(System.Logger.Level.WARNING, "quarantine: cannot index " + dir + ": " + e);
      return;
    }
    for (Map.Entry<String, Path> e : byName.entrySet()) {
      String name = e.getKey();
      String stem = name.substring(0, name.length() - ".cbor".length());
      int dash = stem.lastIndexOf('-');
      long size;
      try {
        size = Files.size(e.getValue());
      } catch (IOException io) {
        continue;
      }
      Entry entry = new Entry(e.getValue(), dir.resolve(stem + ".json"), size, null);
      entry.written = true;
      if (dash > 0) {
        bySha12.putIfAbsent(stem.substring(dash + 1), entry);
      }
      oldestFirst.addLast(entry);
      totalBytes += size;
    }
    evict();
  }

  private String sidecarBase(
      Item item, Instant now, String sha, String prefix, int len, int stored) {
    StringBuilder b = new StringBuilder(512);
    b.append("{\"utc\":").append(quote(now.toString()));
    b.append(",\"protocol\":").append(quote(item.protocol()));
    b.append(",\"direction\":").append(quote(item.direction()));
    b.append(",\"peer\":").append(quote(item.peer()));
    b.append(",\"eraArm\":").append(item.eraArm() == null ? "null" : item.eraArm().toString());
    b.append(",\"messageTag\":").append(quote(item.messageTag()));
    Throwable f = item.failure();
    b.append(",\"exception\":").append(quote(f == null ? null : f.getClass().getName()));
    b.append(",\"message\":").append(quote(f == null ? null : f.getMessage()));
    b.append(",\"causes\":[");
    List<String> causes = new ArrayList<>();
    Throwable c = f == null ? null : f.getCause();
    for (; c != null && causes.size() < 8; c = c.getCause()) {
      causes.add(quote(c.getClass().getName() + ": " + c.getMessage()));
    }
    b.append(String.join(",", causes)).append(']');
    b.append(",\"length\":").append(len);
    b.append(",\"storedLength\":").append(stored);
    b.append(",\"truncated\":").append(stored < len);
    b.append(",\"sha256\":").append(quote(sha));
    b.append(",\"prefixHex\":").append(quote(prefix));
    b.append(",\"note\":").append(quote(item.note()));
    b.append(",\"nodeVersion\":").append(quote(nodeVersion));
    return b.toString();
  }

  private static void atomicWrite(Path target, byte[] content) throws IOException {
    Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
    try {
      Files.write(tmp, content);
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException | RuntimeException ignored) {
        // the boot sweep (indexExisting) removes it
      }
      throw e;
    }
  }

  private void count(String protocol, int kind) {
    LongAdder[] c =
        counters.computeIfAbsent(
            protocol, k -> new LongAdder[] {new LongAdder(), new LongAdder(), new LongAdder()});
    c[kind].increment();
  }

  private Map<String, Long> snapshot(int kind) {
    Map<String, Long> out = new TreeMap<>();
    counters.forEach((k, v) -> out.put(k, v[kind].sum()));
    return out;
  }

  /** The tag of a {@code [tag, ...]} message, when the bytes start that way. */
  public static String messageTagOf(byte[] buf, int off, int len) {
    if (buf == null || len < 2) {
      return null;
    }
    int head = buf[off] & 0xFF;
    int major = head >>> 5;
    int first = buf[off + 1] & 0xFF;
    if ((major == 4) && (first >>> 5) == 0 && (first & 0x1F) < 24) {
      return Integer.toString(first & 0x1F);
    }
    return null;
  }

  static String describe(Throwable f) {
    if (f == null) {
      return "?";
    }
    StringBuilder b = new StringBuilder(f.getClass().getSimpleName());
    b.append(": ").append(f.getMessage());
    Throwable c = f.getCause();
    if (c != null) {
      b.append(" (cause ").append(c.getClass().getSimpleName());
      b.append(": ").append(c.getMessage()).append(')');
    }
    return b.toString();
  }

  static String sanitise(String s) {
    if (s == null || s.isEmpty()) {
      return "unknown";
    }
    StringBuilder b = new StringBuilder(Math.min(s.length(), 64));
    for (int i = 0; i < s.length() && b.length() < 64; i++) {
      char c = s.charAt(i);
      b.append(Character.isLetterOrDigit(c) || c == '.' || c == '-' ? c : '_');
    }
    return b.toString();
  }

  private static String quote(String s) {
    if (s == null) {
      return "null";
    }
    StringBuilder b = new StringBuilder(s.length() + 2).append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }

  private static String sha256(byte[] buf, int off, int len) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      md.update(buf, off, len);
      return HEX.formatHex(md.digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static long longProperty(String key, long fallback) {
    String v = System.getProperty(PROPERTY_PREFIX + key);
    if (v == null || v.isBlank()) {
      return fallback;
    }
    try {
      return Long.parseLong(v.trim());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
