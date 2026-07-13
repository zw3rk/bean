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

import com.zw3rk.bean.cbor.CborDecoder;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborUnderflowException;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A duplex byte channel for one mini-protocol over the mux. Outbound: {@link #send} hands a payload
 * to the mux egress (split into SDUs as needed). Inbound: the mux ingress {@link #deliver}s SDU
 * payloads, which accumulate into a buffer; {@link #receive} decodes one CBOR message, blocking
 * until enough bytes have arrived (a message may span several SDUs, and one SDU may hold several
 * messages).
 *
 * <p>Reassembly and locating/copying one message out of the buffer happen under a single lock so
 * the ingress thread and the protocol thread never see a torn buffer; the CBOR decode then runs on
 * that private copy <b>outside</b> the lock (PERF-12), so a large-body decode never stalls the
 * mux-ingress thread (and, through it, every other channel on the connection).
 */
public final class MuxChannel {

  private final Mux mux;
  private final int protocolId;
  private final boolean responder;

  /**
   * Coarse upper bound on the inbound reassembly buffer: a peer cannot make us hold more than this
   * many un-decoded bytes (a remote-OOM guard). Generously above any legitimate single message; the
   * per-mini-protocol {@code ProtocolSizeLimits} are a finer follow-up (review H-7). A power of two
   * so the doubling-grow lands exactly on it.
   */
  public static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

  /**
   * Per-mini-protocol inbound reassembly cap (the un-decoded bytes a peer can make us hold before
   * we tear the channel down) for the <b>Node-to-Node</b> protocols — the ouroboros-network {@code
   * maximumIngressQueue} values, which already fold in a +10% safety margin. A single blanket cap
   * lets a peer buffer 16 MiB on a channel whose legitimate ceiling is ~462 KB (ChainSync) — a
   * per-peer memory-amplification vector; the per-protocol caps close it. Sourced from {@code
   * cardano-diffusion/Cardano.Network.NodeToNode} (verified vs upstream {@code main}): ChainSync =
   * {@code 300·1400·1.1}; BlockFetch = {@code max(10·2097154, 100·90112)·1.1}; TxSubmission2 =
   * {@code 10·(44+65540)·1.1}; KeepAlive = {@code 1280·1.1}; Handshake = {@code 4·1440} (its
   * per-message {@code ProtocolSizeLimits}, as it runs before the mux). The Node-to-Client
   * protocols (5/6/7/9) and provisional Leios ids (16..19) keep the generous {@link
   * #MAX_MESSAGE_BYTES} — a {@code LocalStateQuery} whole-UTxO result and Leios EB fetch payloads
   * are legitimately large — as do unknown ids.
   */
  static int ingressCapFor(int protocolId) {
    return switch (protocolId) {
      case 0 -> 5_760; // Handshake (N2N + N2C): 4 * 1440
      case 2 -> 462_000; // ChainSync
      case 3 -> 23_068_694; // BlockFetch
      case 4 -> 721_424; // TxSubmission2
      case 8 -> 1_408; // KeepAlive
      case 10 -> 5_760; // PeerSharing: 4 * 1440 (≤255 addrs * 16B, one TCP initial window)
      default -> MAX_MESSAGE_BYTES; // N2C (5/6/7/9) + unknown
    };
  }

  /**
   * Threshold for compacting the reassembly buffer: when readPos exceeds this value after a
   * successful decode, shift the unconsumed bytes to the start of the buffer to keep the active
   * window compact. Chosen at 65536 (64 KiB) — large enough to avoid excessive copying, small
   * enough to bound the working set.
   */
  private static final int COMPACT_THRESHOLD = 65536;

  /**
   * Baseline capacity of the reassembly buffer — its initial size and the size {@link #compact()}
   * shrinks an over-grown, fully-drained buffer back down to (PERF-9). A single catch-up burst
   * grows {@link #buf} by doubling (up to the per-protocol {@link #ingressCapFor} cap, e.g. 23 MB
   * for BlockFetch); without a shrink it would stay multi-MB for the whole connection lifetime.
   */
  private static final int BASELINE_BUF_BYTES = 4096;

  /**
   * Only reclaim a fully-drained backing array once it has grown past this (PERF-9). Set above the
   * largest <b>bounded</b> Node-to-Node ingress cap (TxSubmission2 = 721 KB, ChainSync = 462 KB) so
   * the bounded protocols never thrash (allocate + free their backing array on every drain); only a
   * BlockFetch catch-up burst (cap 23 MB) or the generous N2C/Leios channels ratchet past it — and
   * those multi-MB arrays are exactly the G1 humongous allocations (old-gen fragmentation, mixed-GC
   * pressure) this shrink targets on the shared -Xmx3g box.
   */
  private static final int SHRINK_THRESHOLD = 1024 * 1024;

  /**
   * Lenient receiveItem() scanner nesting guard. It accepts non-canonical widths for Leios peers,
   * but it must still reject depth bombs before recursive scanning consumes unbounded stack/CPU.
   */
  private static final int MAX_CBOR_SCAN_DEPTH = 512;

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition more = lock.newCondition();
  private byte[] buf = new byte[BASELINE_BUF_BYTES];
  private int readPos;
  private int writePos;
  private boolean closed;
  private final int maxMessageBytes;

  // Diagnostic activity counters (for the mux drop log): how much this channel sent/received and
  // how
  // long since its last activity — so a connection drop can name which mini-protocols were live.
  private final AtomicLong sent = new AtomicLong();
  private final AtomicLong received = new AtomicLong();
  private volatile long lastActivityNanos = System.nanoTime();

  /** Package-private: a custom reassembly bound (callers pass {@link #ingressCapFor}). */
  MuxChannel(Mux mux, int protocolId, boolean responder, int maxMessageBytes) {
    this.mux = mux;
    this.protocolId = protocolId;
    this.responder = responder;
    this.maxMessageBytes = maxMessageBytes;
  }

  /** The mini-protocol number this channel carries. */
  public int protocolId() {
    return protocolId;
  }

  /** Whether this channel is the responder (server) side of the mini-protocol. */
  public boolean responder() {
    return responder;
  }

  /** Whether the channel is still open (the bearer has not torn down) — for blocking-wait loops. */
  public boolean isOpen() {
    lock.lock();
    try {
      return !closed;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Test seam (package-private): the current capacity of the reassembly backing array. A regression
   * asserts the PERF-9 shrink-to-baseline behaviour — grow on a catch-up burst, then shrink back
   * once the buffer fully drains — without reflection. Not part of the public channel API.
   */
  int reassemblyCapacityForTest() {
    lock.lock();
    try {
      return buf.length;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Test seam (package-private): whether the calling thread currently holds this channel's lock. A
   * regression asserts that the CBOR decode in {@link #receive} runs OUTSIDE the lock (PERF-12) — a
   * large-body decode must not hold the lock and stall the single mux-ingress thread (and thus
   * every other channel on the connection). Not part of the public channel API.
   */
  boolean lockHeldByCurrentThreadForTest() {
    return lock.isHeldByCurrentThread();
  }

  /**
   * Send one message payload, tagged with this channel's direction (the SDU M-bit: set for the
   * responder side); the mux splits into SDUs.
   */
  public void send(byte[] payload) {
    sent.incrementAndGet();
    lastActivityNanos = System.nanoTime();
    mux.writeSdu(protocolId, responder, payload, 0, payload.length);
  }

  /**
   * A compact one-token activity summary for the drop log, e.g. {@code cs.i r12/s5@1500ms}
   * (chain-sync initiator, 12 received, 5 sent, last active 1500 ms ago) — names which
   * mini-protocols were live (and which never spoke) when the connection terminated. A trailing
   * {@code ,AWAIT} marks a channel where we had sent more than we received (an unanswered request
   * outstanding at the drop, e.g. a BlockFetch range never delivered) — the peer cut us off
   * mid-request, distinct from an idle close.
   */
  String describe(long nowNanos) {
    long ageMs = (nowNanos - lastActivityNanos) / 1_000_000L;
    long r = received.get();
    long s = sent.get();
    return protoName(protocolId)
        + (responder ? ".r" : ".i")
        + " r"
        + r
        + "/s"
        + s
        + "@"
        + ageMs
        + "ms"
        + (s > r ? ",AWAIT" : "");
  }

  private static String protoName(int id) {
    return switch (id) {
      case 0 -> "hs"; // handshake
      case 2 -> "cs"; // chain-sync
      case 3 -> "bf"; // block-fetch
      case 4 -> "tx"; // tx-submission2
      case 8 -> "ka"; // keep-alive
      case 10 -> "ps"; // peer-sharing
      default -> "p" + id;
    };
  }

  /**
   * Decode the next inbound message, blocking until the buffered bytes contain a complete CBOR
   * item. Throws {@link MuxException} if the channel closes first.
   */
  public <T> T receive(CborDecoder<T> decoder) {
    // PERF-12: locate + copy the framed message bytes under the lock, then decode them OFF the
    // lock.
    // A large-body decode must not hold the lock and stall the single mux-ingress thread — that
    // would starve every other channel on the connection (e.g. ChainSync headers).
    return decodeMessage(decoder, awaitNextMessage());
  }

  /**
   * As {@link #receive(CborDecoder)} but bounded by a per-message response deadline: if a complete
   * message does not arrive within {@code timeoutNanos}, throw a {@link MuxException} naming the
   * timeout instead of blocking indefinitely. This is the per-mini-protocol response-time limit a
   * peer that holds agency is bound by (ouroboros-network {@code ProtocolTimeLimits}); the
   * KeepAlive initiator uses it to detect a peer that accepted our probe but never replies (gap
   * #103). A non-positive {@code timeoutNanos} is treated as no deadline (delegates to the blocking
   * {@link #receive(CborDecoder)}).
   *
   * @throws MuxException if the channel closes first, or no complete message arrives in time
   */
  public <T> T receive(CborDecoder<T> decoder, long timeoutNanos) {
    if (timeoutNanos <= 0) {
      return receive(decoder);
    }
    // PERF-12: as receive(decoder), but the boundary-find/copy is bounded by the response deadline;
    // the strict decode still runs off the lock.
    return decodeMessage(decoder, awaitNextMessage(timeoutNanos));
  }

  // Called by the mux ingress thread.
  void deliver(byte[] data, int off, int len) {
    received.incrementAndGet();
    lastActivityNanos = System.nanoTime();
    lock.lock();
    try {
      append(data, off, len);
      more.signalAll();
    } finally {
      lock.unlock();
    }
  }

  // Called by the mux on teardown.
  void closeChannel() {
    lock.lock();
    try {
      closed = true;
      more.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Return the raw bytes of the next inbound CBOR item, blocking until one is fully buffered.
   * Unlike {@link #receive}, the item boundary is found by a <b>lenient</b> scan that accepts
   * non-canonical (fixed-width) integers — needed for protocols whose peer (e.g. the Leios
   * testnet's cborg node) does not emit canonical CBOR. The caller decodes the returned bytes with
   * its own lenient codec. Throws {@link MuxException} if the channel closes first.
   */
  public byte[] receiveItem() {
    // The lenient item bytes are already found + copied under the lock (PERF-12); the caller's own
    // lenient codec then decodes them off the lock.
    return awaitNextMessage();
  }

  /**
   * Wait (uninterruptibly) until a complete framed message is buffered, then remove and return a
   * copy of its bytes; throws {@link MuxException} if the channel closes first. The lock is held
   * only for the boundary-find + copy (PERF-12) — the caller decodes the returned copy off the
   * lock.
   */
  private byte[] awaitNextMessage() {
    lock.lock();
    try {
      while (true) {
        byte[] message = takeNextMessageBytes();
        if (message != null) {
          return message;
        }
        if (closed) {
          throw new MuxException("mux channel " + protocolId + " closed");
        }
        more.awaitUninterruptibly();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * As {@link #awaitNextMessage()} but bounded by {@code timeoutNanos} (assumed positive): throws a
   * {@link MuxException} naming the timeout if no complete message arrives in time.
   */
  private byte[] awaitNextMessage(long timeoutNanos) {
    boolean interrupted = false;
    lock.lock();
    try {
      // Absolute deadline against the monotonic clock: re-arm the wait with the remaining budget on
      // every spurious wakeup / partial delivery, so the total wait is bounded by timeoutNanos.
      long deadline = System.nanoTime() + timeoutNanos;
      while (true) {
        byte[] message = takeNextMessageBytes();
        if (message != null) {
          return message;
        }
        if (closed) {
          throw new MuxException("mux channel " + protocolId + " closed");
        }
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new MuxException(
              "mux channel "
                  + protocolId
                  + " receive timed out after "
                  + (timeoutNanos / 1_000_000L)
                  + "ms with no complete inbound message (unresponsive peer)");
        }
        // We recompute the remaining time from the absolute deadline on the next loop iteration, so
        // this tolerates both spurious wakeups and a short interrupted wait — the deadline check
        // above is the sole exit. The blocking receive() is uninterruptible by contract; we
        // preserve
        // that by remembering an interrupt and restoring it once on return (clearing it for the
        // wait
        // keeps awaitNanos from spinning).
        try {
          more.awaitNanos(remaining);
        } catch (InterruptedException ignored) {
          interrupted = true;
        }
      }
    } finally {
      lock.unlock();
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Locate the next complete CBOR item in the reassembly buffer and, if present, copy its bytes out
   * and advance the read cursor past it (compacting the buffer); returns {@code null} if the
   * buffered bytes do not yet contain a complete item. The lenient structural scan finds the item
   * boundary without copying payload, so only the exact framed message is copied. Advancing the
   * read cursor here — under the lock, before the copy is handed to the off-lock decode — is what
   * lets {@link #deliver} reclaim/grow the buffer safely while a decode runs (PERF-12). Must be
   * called with {@link #lock} held.
   */
  private byte[] takeNextMessageBytes() {
    if (writePos > readPos) {
      int len = cborItemLength(buf, readPos, writePos);
      if (len > 0) {
        byte[] message = Arrays.copyOfRange(buf, readPos, readPos + len);
        readPos += len;
        compact();
        return message;
      }
    }
    return null;
  }

  /**
   * Decode one framed message from its own byte range, OUTSIDE the channel lock (PERF-12). The
   * decoder must consume exactly the framed bytes (the {@link CborDecoder} contract: one item); we
   * verify that, so a peer whose non-canonical encoding the lenient boundary scan accepted but the
   * strict decoder frames differently is torn down (fail-closed) rather than silently mis-framed. A
   * {@link CborUnderflowException} here would mean the boundary scan and the strict decoder
   * disagree on completeness — impossible for a well-formed item — and surfaces as a decode failure
   * (the channel is going down regardless).
   */
  private static <T> T decodeMessage(CborDecoder<T> decoder, byte[] message) {
    CborReader reader = new CborReader(MemorySegment.ofArray(message), 0, message.length);
    T decoded = decoder.decode(reader);
    if (reader.position() != message.length) {
      throw new MuxException(
          "mux channel decode consumed "
              + reader.position()
              + " of "
              + message.length
              + " framed bytes (non-canonical or trailing data)");
    }
    return decoded;
  }

  /** Byte length of the first complete CBOR item in {@code b[off,limit)}, or -1 if incomplete. */
  private static int cborItemLength(byte[] b, int off, int limit) {
    int end = scanItem(b, off, limit, 0);
    return end < 0 ? -1 : end - off;
  }

  /** Lenient single-item CBOR scan: returns the end offset, or -1 if more bytes are needed. */
  private static int scanItem(byte[] b, int p, int limit, int depth) {
    if (depth > MAX_CBOR_SCAN_DEPTH) {
      throw new MuxException("CBOR item exceeds lenient scanner nesting depth");
    }
    if (p >= limit) {
      return -1;
    }
    int ib = b[p++] & 0xFF;
    int major = ib >>> 5;
    int ai = ib & 0x1F;

    if (ai == 31) { // indefinite-length container (array/map/string) — items until a break (0xFF)
      return switch (major) {
        case 2, 3, 4 -> scanUntilBreak(b, p, limit, false, depth + 1);
        case 5 -> scanUntilBreak(b, p, limit, true, depth + 1); // map: key+value pairs
        default ->
            throw new MuxException("unexpected break/indefinite (major " + major + ") in scan");
      };
    }
    if (ai == 28 || ai == 29 || ai == 30) {
      throw new MuxException("reserved CBOR additional-info " + ai + " in lenient scan");
    }
    long arg;
    if (ai < 24) {
      arg = ai;
    } else if (ai == 24) {
      if (p + 1 > limit) return -1;
      arg = b[p] & 0xFFL;
      p += 1;
    } else if (ai == 25) {
      if (p + 2 > limit) return -1;
      arg = beLong(b, p, 2);
      p += 2;
    } else if (ai == 26) {
      if (p + 4 > limit) return -1;
      arg = beLong(b, p, 4);
      p += 4;
    } else { // ai == 27
      if (p + 8 > limit) return -1;
      arg = beLong(b, p, 8);
      p += 8;
    }
    if (arg < 0) {
      throw new MuxException("CBOR argument exceeds signed 64-bit scanner bound");
    }
    switch (major) {
      case 0, 1, 7:
        return p; // integer / simple+float (arg bytes already consumed)
      case 2, 3:
        { // byte/text string
          if (arg > limit - p) return -1;
          return (int) (p + arg);
        }
      case 4:
        { // array
          for (long i = 0; i < arg; i++) {
            p = scanItem(b, p, limit, depth + 1);
            if (p < 0) return -1;
          }
          return p;
        }
      case 5:
        { // map
          if (arg > Long.MAX_VALUE / 2) {
            throw new MuxException("CBOR map pair count exceeds scanner bound");
          }
          for (long i = 0; i < 2 * arg; i++) {
            p = scanItem(b, p, limit, depth + 1);
            if (p < 0) return -1;
          }
          return p;
        }
      case 6: // tag, then one tagged item
        return scanItem(b, p, limit, depth + 1);
      default:
        throw new MuxException("invalid CBOR major " + major + " in lenient scan");
    }
  }

  /**
   * Scan an indefinite-length container's items until the break marker (0xFF); {@code pairs} for
   * maps.
   */
  private static int scanUntilBreak(byte[] b, int p, int limit, boolean pairs, int depth) {
    while (true) {
      if (p >= limit) return -1;
      if ((b[p] & 0xFF) == 0xFF) return p + 1; // consume the break
      p = scanItem(b, p, limit, depth);
      if (p < 0) return -1;
      if (pairs) {
        if (p >= limit) return -1;
        p = scanItem(b, p, limit, depth); // the value of this map pair
        if (p < 0) return -1;
      }
    }
  }

  private static long beLong(byte[] b, int p, int n) {
    long v = 0;
    for (int i = 0; i < n; i++) {
      v = (v << 8) | (b[p + i] & 0xFFL);
    }
    return v;
  }

  private void append(byte[] data, int off, int len) {
    // Bound the un-decoded reassembly: a peer that never completes a message (or sends an oversized
    // one) must not grow the buffer without limit (remote OOM). Tear the channel down instead.
    if ((long) (writePos - readPos) + len > maxMessageBytes) {
      throw new MuxException(
          "mux channel "
              + protocolId
              + " reassembly would exceed "
              + maxMessageBytes
              + " bytes; closing (oversized/incomplete message)");
    }
    if (writePos + len > buf.length) {
      // Reclaim already-consumed prefix before growing.
      if (readPos > 0) {
        System.arraycopy(buf, readPos, buf, 0, writePos - readPos);
        writePos -= readPos;
        readPos = 0;
      }
      if (writePos + len > buf.length) {
        int cap = buf.length;
        while (cap < writePos + len) {
          cap <<= 1;
        }
        buf = Arrays.copyOf(buf, Math.min(cap, maxMessageBytes));
      }
    }
    System.arraycopy(data, off, buf, writePos, len);
    writePos += len;
  }

  private void compact() {
    if (readPos == writePos) {
      readPos = 0;
      writePos = 0;
      // PERF-9: the buffer is now fully drained, so we can safely release an over-grown backing
      // array back to the baseline. A catch-up burst can ratchet buf to multi-MB (BlockFetch cap
      // 23 MB); at -Xmx3g those are G1 humongous allocations that fragment old-gen for the whole
      // connection lifetime. Shrinking only when empty means we never move the bytes of a
      // partially-buffered message; the bounded protocols (caps < SHRINK_THRESHOLD) never trip it,
      // so there is no allocate/free thrash on the steady-state small-message path.
      if (buf.length > SHRINK_THRESHOLD) {
        buf = new byte[BASELINE_BUF_BYTES];
      }
    } else if (readPos >= COMPACT_THRESHOLD) {
      System.arraycopy(buf, readPos, buf, 0, writePos - readPos);
      writePos -= readPos;
      readPos = 0;
    }
  }
}
