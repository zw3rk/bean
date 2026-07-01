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
 * <p>The reassembly buffer and decode happen under a single lock so the ingress thread and the
 * protocol thread never see a torn buffer.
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

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition more = lock.newCondition();
  private byte[] buf = new byte[4096];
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
    lock.lock();
    try {
      while (true) {
        if (writePos > readPos) {
          CborReader reader = new CborReader(MemorySegment.ofArray(buf), readPos, writePos);
          try {
            T message = decoder.decode(reader);
            readPos = (int) reader.position();
            compact();
            return message;
          } catch (CborUnderflowException needMoreBytes) {
            // Incomplete prefix: fall through and wait for more SDUs.
          }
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
    boolean interrupted = false;
    lock.lock();
    try {
      // Absolute deadline against the monotonic clock: re-arm the wait with the remaining budget on
      // every spurious wakeup / partial delivery, so the total wait is bounded by timeoutNanos.
      long deadline = System.nanoTime() + timeoutNanos;
      while (true) {
        if (writePos > readPos) {
          CborReader reader = new CborReader(MemorySegment.ofArray(buf), readPos, writePos);
          try {
            T message = decoder.decode(reader);
            readPos = (int) reader.position();
            compact();
            return message;
          } catch (CborUnderflowException needMoreBytes) {
            // Incomplete prefix: fall through and wait for more SDUs (subject to the deadline).
          }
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
        // Wait up to the remaining budget. We recompute the remaining time from the absolute
        // deadline on the next loop iteration, so this tolerates both spurious wakeups and a short
        // interrupted wait — the deadline check above is the sole exit. The blocking receive() is
        // uninterruptible by contract; we preserve that here by remembering an interrupt and
        // restoring it once on return (clearing it for the wait keeps awaitNanos from spinning).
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
    } else if (readPos >= COMPACT_THRESHOLD) {
      System.arraycopy(buf, readPos, buf, 0, writePos - readPos);
      writePos -= readPos;
      readPos = 0;
    }
  }
}
