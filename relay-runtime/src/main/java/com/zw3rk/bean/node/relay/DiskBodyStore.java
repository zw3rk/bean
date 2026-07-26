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
package com.zw3rk.bean.node.relay;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * An <b>off-heap</b> body store: block bodies live in segment files on disk, and the heap holds
 * only a small offset index (hash → segment + offset + length) — never the bytes — so a
 * mainnet-sized or memory-constrained relay keeps its body window off the JVM heap entirely (the OS
 * page cache keeps the hot tip resident, so the diffusion-critical serve path stays a memory read).
 * This reuses {@code storage.ImmutableDb}'s <b>pattern</b> (offset index on heap, bytes on disk,
 * whole-segment unlink GC) but not the class: {@code ImmutableDb} assumes a settled, never-reorged,
 * monotone-blockNo chain, whereas the relay's window reorgs and reuses block numbers — so this
 * store is keyed by <b>header hash</b> and supports per-entry {@link #remove} for reorg/eviction.
 *
 * <p>Bodies are appended to the active segment; when it reaches {@code segmentBytes} a fresh
 * segment opens. {@link #remove} drops the offset-index entry and decrements its segment's live
 * count; a sealed segment whose live count hits zero is unlinked. So on-disk size stays bounded by
 * the window the {@link WindowedChainReader} retains (it calls {@code remove} as the header ring
 * evicts/reorgs).
 *
 * <p><b>No durability:</b> the relay is ephemeral (re-syncs its window on boot), so writes are not
 * fsync'd and the whole directory is deleted on {@link #close}. <b>Not internally synchronized:</b>
 * every call is made under the {@code WindowedChainReader} monitor (single logical caller); a
 * {@link #get} therefore does its file read under that lock — the same shape {@code ChainDb}/{@code
 * ImmutableDb} already use on the full node. (A literal {@code MemorySegment} mmap of the sealed
 * segments is a possible future read-path optimization; positional file reads + the OS page cache
 * already achieve the off-heap goal.)
 */
final class DiskBodyStore implements BodyStore {

  /** Default segment size: a handful of segments span even a mainnet (k=2160) body window. */
  static final long DEFAULT_SEGMENT_BYTES = 64L * 1024 * 1024;

  /** Heap index entry — segment + offset + length, never the bytes. */
  private record Loc(int segId, long offset, int len) {}

  /** A segment file: its channel, current write size, and how many of its bodies are still live. */
  private static final class Segment {
    final int id;
    final Path path;
    final FileChannel channel;
    long size;
    int live;
    boolean sealed;

    Segment(int id, Path path, FileChannel channel) {
      this.id = id;
      this.path = path;
      this.channel = channel;
    }
  }

  private final Path dir;
  private final long segmentBytes;
  // Keyed by HashKey (content-addressed over the raw hash bytes), not a hex String, so a get/put/
  // remove allocates only a tiny wrapper per probe instead of a 64-char String (PERF-11).
  private final Map<ByteKey, Loc> index = new HashMap<>();
  private final Map<Integer, Segment> segments = new HashMap<>();
  private int nextSegId;
  private Segment active;

  DiskBodyStore(Path dir) {
    this(dir, DEFAULT_SEGMENT_BYTES);
  }

  DiskBodyStore(Path dir, long segmentBytes) {
    if (segmentBytes < 1) {
      throw new IllegalArgumentException("segmentBytes must be >= 1");
    }
    this.dir = dir;
    this.segmentBytes = segmentBytes;
    try {
      Files.createDirectories(dir);
      // Start clean — the relay re-syncs its window on boot, so any stale segments are dead.
      deleteStaleSegments();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot initialise disk body store at " + dir, e);
    }
  }

  @Override
  public void put(byte[] hash, byte[] body) {
    try {
      // Roll to a fresh segment when the active one is non-empty and this body would overflow it
      // (a single body larger than segmentBytes still gets written — into its own segment).
      if (active == null || (active.size > 0 && active.size + body.length > segmentBytes)) {
        rollSegment();
      }
      long offset = active.size;
      writeFully(active.channel, ByteBuffer.wrap(body), offset);
      active.size += body.length;
      active.live++;
      // A re-put of the same hash (e.g. refetch) leaves the prior copy as dead bytes in its
      // segment;
      // decrement that segment's live count so it can still be GC'd.
      // The stored key must own its bytes independently of the caller's array (the original hex
      // String did): clone the hash here (the trust boundary), borrow it on the transient
      // get/remove
      // lookups. A 32-byte clone per put is negligible; the eliminated 64-char String is on the hot
      // serve get path.
      Loc prior = index.put(ByteKey.owned(hash), new Loc(active.id, offset, body.length));
      if (prior != null) {
        releaseFrom(prior.segId());
      }
    } catch (IOException e) {
      throw new UncheckedIOException("disk body store: put failed in " + dir, e);
    }
  }

  @Override
  public Optional<byte[]> get(byte[] hash) {
    return locate(hash).flatMap(PendingRead::read);
  }

  @Override
  public Optional<PendingRead> locate(byte[] hash) {
    // Resolve the index under the caller's monitor (a cheap map lookup) and capture the segment
    // channel + offset + length; the actual positional read is deferred to PendingRead.read(), run
    // OUTSIDE that monitor (RELAY-12) so a cold (page-cache-missing) pread never serializes the
    // serve path. Capturing the FileChannel directly (not re-resolving `segments` at read time) is
    // what makes the deferred read lock-free.
    Loc loc = index.get(ByteKey.borrowed(hash));
    if (loc == null) {
      return Optional.empty();
    }
    Segment seg = segments.get(loc.segId());
    if (seg == null) {
      return Optional.empty(); // should not happen (a live Loc implies a live segment)
    }
    FileChannel channel = seg.channel;
    long offset = loc.offset();
    int len = loc.len();
    return Optional.of(
        () -> {
          try {
            byte[] body = new byte[len];
            // Positional FileChannel reads are thread-safe and don't touch the channel position.
            // Segments are append-only and their ids are never reused, so (offset,len) always names
            // the same bytes — until the whole segment is unlinked (reorg/eviction), which closes
            // this channel. A close mid-read surfaces as a (Closed/Async)ChannelException; we treat
            // it as a miss (empty) so the caller refetches rather than returning torn/partial
            // bytes.
            readFully(channel, ByteBuffer.wrap(body), offset);
            return Optional.of(body);
          } catch (IOException evictedMidRead) {
            return Optional.empty();
          }
        });
  }

  @Override
  public void remove(byte[] hash) {
    Loc loc = index.remove(ByteKey.borrowed(hash));
    if (loc != null) {
      releaseFrom(loc.segId());
    }
  }

  @Override
  public void clear() {
    for (Segment seg : segments.values()) {
      closeAndDelete(seg);
    }
    segments.clear();
    index.clear();
    active = null;
  }

  @Override
  public void close() {
    clear();
    try {
      Files.deleteIfExists(dir); // best-effort: only succeeds if now empty
    } catch (IOException ignored) {
      // leftover dir is harmless (ephemeral); nothing else to do on shutdown
    }
  }

  /** On-disk segment files currently open (for observability/tests). */
  int segmentCount() {
    return segments.size();
  }

  /** Content key with owned bytes for stored keys and a borrow-only lookup constructor. */
  private record ByteKey(byte[] bytes) {
    static ByteKey owned(byte[] bytes) {
      return new ByteKey(bytes.clone());
    }

    static ByteKey borrowed(byte[] bytes) {
      return new ByteKey(bytes);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ByteKey key && Arrays.equals(bytes, key.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  // ---- internals -------------------------------------------------------------------------------

  /** Seal the active segment (delete it if already dead) and open a fresh active one. */
  private void rollSegment() throws IOException {
    if (active != null) {
      active.sealed = true;
      if (active.live == 0) {
        closeAndDelete(active);
        segments.remove(active.id);
      }
    }
    int id = nextSegId++;
    Path path = dir.resolve(String.format("seg-%08d.dat", id));
    FileChannel channel =
        FileChannel.open(
            path,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING);
    active = new Segment(id, path, channel);
    segments.put(id, active);
  }

  /** Decrement a segment's live count; unlink it once sealed and fully dead. */
  private void releaseFrom(int segId) {
    Segment seg = segments.get(segId);
    if (seg == null) {
      return;
    }
    seg.live--;
    if (seg.live <= 0 && seg.sealed) {
      closeAndDelete(seg);
      segments.remove(segId);
    }
  }

  private void closeAndDelete(Segment seg) {
    if (active == seg) {
      active = null;
    }
    try {
      seg.channel.close();
    } catch (IOException ignored) {
      // closing best-effort
    }
    try {
      Files.deleteIfExists(seg.path);
    } catch (IOException ignored) {
      // a leftover segment file is harmless on an ephemeral store
    }
  }

  private void deleteStaleSegments() throws IOException {
    if (!Files.isDirectory(dir)) {
      return;
    }
    try (var stream = Files.newDirectoryStream(dir, "seg-*.dat")) {
      for (Path p : stream) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void writeFully(FileChannel channel, ByteBuffer buf, long position)
      throws IOException {
    long pos = position;
    while (buf.hasRemaining()) {
      pos += channel.write(buf, pos);
    }
  }

  private static void readFully(FileChannel channel, ByteBuffer buf, long position)
      throws IOException {
    long pos = position;
    while (buf.hasRemaining()) {
      int n = channel.read(buf, pos);
      if (n < 0) {
        throw new IOException("disk body store: unexpected EOF at " + pos);
      }
      pos += n;
    }
  }
}
