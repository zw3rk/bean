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
package com.zw3rk.bean.sentry.spool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.CRC32C;

/**
 * The edge agent's durable upload queue: an append-only log of opaque byte records on local disk,
 * so observations survive a collector outage or a process crash and are uploaded once the link
 * recovers (lode/plan/bean-sentry-design.md §6.2). Records carry a monotonic sequence number; the
 * uploader {@link #replayUnacked} replays everything past the last {@link #ackThrough} and deletes
 * fully-acknowledged segments.
 *
 * <p><b>Crash safety.</b> Each record is framed {@code [0xA5][u64 seq][u32 len][u32 crc32c][bytes]}
 * with a CRC over {@code seq|len|payload}. On {@link #open} the active segment's torn tail (a record
 * left half-written by a crash) is detected by the framing/CRC and the file is truncated back to the
 * last intact record, so a replay never yields a partial record and the next append starts clean.
 *
 * <p><b>Bounded.</b> Segments rotate at {@code segmentBytes}; total on-disk size is capped at {@code
 * maxBytes}. When an append would exceed the cap, fully-acked segments are reclaimed first; if none
 * can be reclaimed the append throws {@link SpoolFullException} — the caller (the event sink) then
 * applies its own priority drop policy (§6.2). This class is generic: it does not know about event
 * priorities. Not thread-safe; confine writes to a single spool-writer thread.
 */
public final class Spool implements AutoCloseable {

  private static final int FRAME_MAGIC = 0xA5;
  private static final int HEADER_BYTES = 1 + 8 + 4 + 4; // magic + seq + len + crc

  private final Path dir;
  private final long segmentBytes;
  private final long maxBytes;

  private final List<Segment> segments = new ArrayList<>(); // sorted by firstSeq, last = active
  private FileChannel activeChannel;
  private long nextSeq;
  private long ackedThroughSeq; // highest contiguously-acknowledged seq (-1 = none)
  private long diskBytes;

  private record Segment(long firstSeq, Path path) {}

  private Spool(Path dir, long segmentBytes, long maxBytes) {
    this.dir = dir;
    this.segmentBytes = segmentBytes;
    this.maxBytes = maxBytes;
  }

  /** A record handed back during {@link #replayUnacked}. */
  @FunctionalInterface
  public interface RecordConsumer {
    void accept(long seq, byte[] record);
  }

  /** Open (creating if needed) a spool rooted at {@code dir}, recovering any torn tail. */
  public static Spool open(Path dir, long segmentBytes, long maxBytes) {
    try {
      Files.createDirectories(dir);
      Spool s = new Spool(dir, segmentBytes, maxBytes);
      s.recover();
      return s;
    } catch (IOException e) {
      throw new UncheckedIOException("opening spool at " + dir, e);
    }
  }

  private void recover() throws IOException {
    ackedThroughSeq = readAckFile();
    List<Path> files;
    try (var stream = Files.list(dir)) {
      files =
          stream
              .filter(p -> p.getFileName().toString().matches("seg-\\d{20}\\.spool"))
              .sorted(Comparator.comparing(p -> p.getFileName().toString()))
              .toList();
    }
    long maxSeq = ackedThroughSeq;
    for (Path p : files) {
      long firstSeq = Long.parseLong(p.getFileName().toString().substring(4, 24));
      segments.add(new Segment(firstSeq, p));
      diskBytes += Files.size(p);
    }
    if (segments.isEmpty()) {
      startSegment(Math.max(0, ackedThroughSeq + 1));
      nextSeq = Math.max(0, ackedThroughSeq + 1);
      return;
    }
    // Scan the active (last) segment for its last intact record; truncate any torn tail.
    Segment active = segments.get(segments.size() - 1);
    byte[] data = Files.readAllBytes(active.path());
    Scan scan = scan(data);
    if (scan.validBytes() != data.length) {
      // Torn tail (crash mid-write) — truncate to the last intact record boundary.
      diskBytes -= (data.length - scan.validBytes());
      try (FileChannel ch = FileChannel.open(active.path(), StandardOpenOption.WRITE)) {
        ch.truncate(scan.validBytes());
      }
    }
    maxSeq = Math.max(maxSeq, scan.lastSeq());
    // Also account earlier segments' last seq (in case the active segment was empty/torn fully).
    for (Segment seg : segments) {
      if (seg == active) {
        continue;
      }
      maxSeq = Math.max(maxSeq, scan(Files.readAllBytes(seg.path())).lastSeq());
    }
    nextSeq = maxSeq + 1;
    activeChannel = FileChannel.open(active.path(), StandardOpenOption.WRITE);
    activeChannel.position(activeChannel.size());
  }

  /** Append a record; returns its assigned sequence number. */
  public long append(byte[] record) {
    int frameLen = HEADER_BYTES + record.length;
    try {
      rotateIfNeeded(frameLen);
      enforceCap(frameLen);
      long seq = nextSeq;
      ByteBuffer buf = ByteBuffer.allocate(frameLen);
      buf.put((byte) FRAME_MAGIC);
      buf.putLong(seq);
      buf.putInt(record.length);
      buf.putInt(crc(seq, record));
      buf.put(record);
      buf.flip();
      while (buf.hasRemaining()) {
        activeChannel.write(buf);
      }
      nextSeq++;
      diskBytes += frameLen;
      return seq;
    } catch (IOException e) {
      throw new UncheckedIOException("appending to spool", e);
    }
  }

  /** Force buffered writes to stable storage. */
  public void flush() {
    try {
      if (activeChannel != null) {
        activeChannel.force(true);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("flushing spool", e);
    }
  }

  /** Replay every not-yet-acknowledged record in sequence order. Stops at a torn tail. */
  public void replayUnacked(RecordConsumer consumer) {
    try {
      for (Segment seg : segments) {
        byte[] data = Files.readAllBytes(seg.path());
        int off = 0;
        while (off + HEADER_BYTES <= data.length) {
          Frame f = readFrame(data, off);
          if (f == null) {
            break; // torn/corrupt tail
          }
          if (f.seq() > ackedThroughSeq) {
            consumer.accept(f.seq(), f.payload());
          }
          off = f.endOffset();
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("replaying spool", e);
    }
  }

  /** Acknowledge through {@code seq} and reclaim segments whose records are all acknowledged. */
  public void ackThrough(long seq) {
    if (seq <= ackedThroughSeq) {
      return;
    }
    ackedThroughSeq = seq;
    writeAckFile(seq);
    // A non-active segment is fully acked when the next segment's firstSeq-1 <= ackedThroughSeq.
    try {
      while (segments.size() > 1) {
        Segment first = segments.get(0);
        long lastSeqInFirst = segments.get(1).firstSeq() - 1;
        if (lastSeqInFirst > ackedThroughSeq) {
          break;
        }
        diskBytes -= Files.size(first.path());
        Files.deleteIfExists(first.path());
        segments.remove(0);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("reclaiming acked segments", e);
    }
  }

  public long nextSeq() {
    return nextSeq;
  }

  public long ackedThroughSeq() {
    return ackedThroughSeq;
  }

  public long diskBytes() {
    return diskBytes;
  }

  @Override
  public void close() {
    try {
      if (activeChannel != null) {
        activeChannel.force(true);
        activeChannel.close();
      }
    } catch (IOException e) {
      throw new UncheckedIOException("closing spool", e);
    }
  }

  // ── internals ────────────────────────────────────────────────────────────────

  private void rotateIfNeeded(int frameLen) throws IOException {
    if (activeChannel != null && activeChannel.size() > 0 && activeChannel.size() + frameLen > segmentBytes) {
      activeChannel.force(true);
      activeChannel.close();
      startSegment(nextSeq);
    }
  }

  private void enforceCap(int frameLen) throws IOException {
    while (diskBytes + frameLen > maxBytes) {
      if (segments.size() <= 1) {
        throw new SpoolFullException(
            "spool at capacity (" + diskBytes + "/" + maxBytes + " bytes) with no reclaimable segment");
      }
      Segment first = segments.get(0);
      long lastSeqInFirst = segments.get(1).firstSeq() - 1;
      if (lastSeqInFirst > ackedThroughSeq) {
        throw new SpoolFullException(
            "spool at capacity (" + diskBytes + "/" + maxBytes + " bytes); oldest segment unacknowledged");
      }
      diskBytes -= Files.size(first.path());
      Files.deleteIfExists(first.path());
      segments.remove(0);
    }
  }

  private void startSegment(long firstSeq) throws IOException {
    Path p = dir.resolve(String.format("seg-%020d.spool", firstSeq));
    activeChannel = FileChannel.open(p, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.READ);
    activeChannel.position(activeChannel.size());
    segments.add(new Segment(firstSeq, p));
  }

  private static int crc(long seq, byte[] payload) {
    CRC32C c = new CRC32C();
    ByteBuffer head = ByteBuffer.allocate(12);
    head.putLong(seq).putInt(payload.length).flip();
    c.update(head);
    c.update(payload);
    return (int) c.getValue();
  }

  private record Frame(long seq, byte[] payload, int endOffset) {}

  /** Parse a frame at {@code off}; returns {@code null} if incomplete or CRC-mismatched. */
  private static Frame readFrame(byte[] data, int off) {
    if (off + HEADER_BYTES > data.length) {
      return null;
    }
    ByteBuffer b = ByteBuffer.wrap(data, off, HEADER_BYTES);
    int magic = b.get() & 0xFF;
    if (magic != FRAME_MAGIC) {
      return null;
    }
    long seq = b.getLong();
    int len = b.getInt();
    int storedCrc = b.getInt();
    if (len < 0 || off + HEADER_BYTES + (long) len > data.length) {
      return null;
    }
    byte[] payload = new byte[len];
    System.arraycopy(data, off + HEADER_BYTES, payload, 0, len);
    if (crc(seq, payload) != storedCrc) {
      return null;
    }
    return new Frame(seq, payload, off + HEADER_BYTES + len);
  }

  private record Scan(int validBytes, long lastSeq) {}

  /** Scan a segment, returning the byte offset of the last intact record's end and its seq. */
  private static Scan scan(byte[] data) {
    int off = 0;
    long lastSeq = -1;
    while (true) {
      Frame f = readFrame(data, off);
      if (f == null) {
        return new Scan(off, lastSeq);
      }
      lastSeq = f.seq();
      off = f.endOffset();
    }
  }

  private Path ackFile() {
    return dir.resolve("ack.seq");
  }

  private long readAckFile() throws IOException {
    Path p = ackFile();
    if (!Files.exists(p)) {
      return -1;
    }
    try {
      return Long.parseLong(Files.readString(p).trim());
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private void writeAckFile(long seq) {
    try {
      Path tmp = dir.resolve("ack.seq.tmp");
      Files.writeString(tmp, Long.toString(seq));
      Files.move(tmp, ackFile(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException("writing ack file", e);
    }
  }
}
