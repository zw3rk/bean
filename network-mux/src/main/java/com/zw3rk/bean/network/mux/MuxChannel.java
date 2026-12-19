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
   * Coarse upper bound on the inbound reassembly buffer for the Node-to-Client protocols,
   * provisional Leios ids (16..19), and unknown ids (a remote-OOM guard on those channels — see
   * {@link #ingressCapFor}). It is <em>not</em> the ceiling across every protocol: BlockFetch's own
   * cap ({@code ingressCapFor(3)} = 23_068_694 bytes, ~22 MiB) is higher (N-LOW-01) because a
   * single block body can legitimately exceed 16 MiB. A power of two so the doubling-grow lands
   * exactly on it.
   */
  public static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

  /** TxSubmission2's protocol-specific inbound reassembly ceiling, including its 10% margin. */
  public static final int TX_SUBMISSION2_MAX_MESSAGE_BYTES = 721_424;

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
    return ingressCapFor(protocolId, false);
  }

  /**
   * Directional cap (W50): what we receive on a channel depends on our role. As <b>initiator</b> we
   * receive the peer's responder replies — a BlockFetch batch or a ChainSync catch-up can
   * legitimately be megabytes, so the upstream {@code maximumIngressQueue} values apply. As
   * <b>responder</b> we receive the peer's initiator <em>requests</em>, which are small: a
   * BlockFetch range point, a ChainSync tip/intersect, a keep-alive cookie. A symmetric cap lets
   * an inbound peer park the initiator-sized allowance (23 MB on BlockFetch) on a channel whose
   * legitimate inbound ceiling is ~80 KiB — the responder-direction values below are upstream's
   * request-side bounds. TxSubmission2 is the exception: both directions carry transaction
   * bodies, so its cap does not narrow.
   */
  static int ingressCapFor(int protocolId, boolean responder) {
    if (!responder) {
      return switch (protocolId) {
        case 0 -> 5_760; // Handshake (N2N + N2C): 4 * 1440
        case 2 -> 462_000; // ChainSync replies (300*1400*1.1)
        case 3 -> 23_068_694; // BlockFetch bodies (max(10*2097154,…)*1.1)
        case 4 -> TX_SUBMISSION2_MAX_MESSAGE_BYTES;
        case 8 -> 1_408; // KeepAlive
        case 10 -> 5_760; // PeerSharing: 4 * 1440 (≤255 addrs * 16B, one TCP initial window)
        default -> MAX_MESSAGE_BYTES; // N2C (5/6/7/9), Leios initiator replies, unknown
      };
    }
    return switch (protocolId) {
      case 0 -> 5_760; // Handshake request (4 * 1440)
      case 2 -> 73_728; // ChainSync requests (~72 KiB)
      case 3 -> 81_920; // BlockFetch range requests (~80 KiB)
      case 4 -> TX_SUBMISSION2_MAX_MESSAGE_BYTES; // responder receives tx bodies — unchanged
      case 8 -> 1_408; // KeepAlive cookie
      case 10 -> 5_760; // PeerSharing request (4 * 1440)
      case 18 -> 65_536; // DemoLeiosNotify: only MsgRequestNext / MsgDone arrive here
      case 19 -> 1_048_576; // DemoLeiosFetch responder (upstream #2593: 1 MiB; initiator stays 66 MB)
      default -> MAX_MESSAGE_BYTES; // N2C / unknown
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
   * Lenient receiveItem() framing nesting guard. It accepts non-canonical widths for Leios peers,
   * but it must still reject depth bombs before scanning consumes unbounded stack/CPU. (The framing
   * is iterative since BEAN-AR-20260818-02, so the bound is on its container stack rather than on
   * JVM recursion; the accepted nesting depth is unchanged.)
   */
  private static final int MAX_CBOR_SCAN_DEPTH = 512;

  private final ReentrantLock lock = new ReentrantLock();
  private final Condition more = lock.newCondition();
  private byte[] buf = new byte[BASELINE_BUF_BYTES];

  /**
   * The {@link #buf} array as a segment, refreshed at every reassignment: the framer and the
   * decoder share it instead of wrapping the array per message. Same lock discipline as {@code buf}
   * itself.
   */
  private MemorySegment bufSegment = MemorySegment.ofArray(buf);

  private int readPos;
  private int writePos;
  private boolean closed;
  private final int maxMessageBytes;

  /**
   * HC58: inbound bytes that arrived after this channel closed (its responder retired, or a framing
   * error ended it). They are dropped, not buffered — nobody will ever read them — but still
   * counted against {@link #maxMessageBytes}, so a peer that keeps writing into a dead channel
   * trips the same bearer teardown an unread live channel would (upstream's ingress-queue
   * overrun), without pinning the bytes in the meantime.
   */
  private long droppedAfterClose;

  /**
   * N-SINK: the ingress bytes this channel currently <em>reports</em>, published for the bearer's
   * AGGREGATE budget ({@code Mux.ingressLoop}). Written only under {@link #lock}, in step with
   * {@link #readPos}/{@link #writePos}; volatile so the single ingress thread can total the
   * bearer's channels without taking every channel's lock on every SDU.
   *
   * <p>Why an aggregate is needed at all: {@link #maxMessageBytes} bounds ONE channel, and a peer
   * simply uses many. Ten admitted ids in two directions came to ~119 MiB per inbound connection,
   * parked one byte below each per-channel cap and held open with a KeepAlive.
   *
   * <p>W50: the reported value is {@link #reportedBufferedBytes()} — the logical un-decoded bytes,
   * but never less than the pinned backing array once {@link #buf} has grown past {@link
   * #SHRINK_THRESHOLD}. Doubling growth pins a 16 MiB array for 8 MiB + 1 B of parked bytes; charging
   * only the logical bytes let exactly that 2× pass under both the per-bearer aggregate and the
   * node-wide budget. Every writer of this field (append, compact, discard) derives it from the
   * same helper, and every retraction subtracts the field's previous value, so drain/close always
   * retracts precisely what was reported — never a leak, never a negative.
   */
  private volatile int bufferedBytes;

  /**
   * The ingress bytes to report for the current buffer state. Caller holds {@link #lock}. An empty
   * buffer reports 0 even though the baseline array is pinned (it is released/reused, not peer-
   * driven heap); a non-empty buffer grown past the shrink threshold reports the whole array,
   * because the whole array is heap the peer is pinning.
   */
  private int reportedBufferedBytes() {
    int logical = writePos - readPos;
    if (logical <= 0) {
      return 0;
    }
    return buf.length > SHRINK_THRESHOLD ? Math.max(logical, buf.length) : logical;
  }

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

  /**
   * The {@link Mux} this channel is multiplexed on. Every mini-protocol on one connection shares
   * one bearer, so there is no way to end just this channel without leaving the others silently
   * unanswered (this class has no peer-visible "this protocol is done" signal — {@link
   * #closeChannel} is called only by the mux tearing itself down); a mini-protocol responder that
   * hits a genuine protocol violation must therefore close the whole {@link Mux} to make the fault
   * observable to the remote peer at all (see {@code LocalStateQueryServer}).
   */
  public Mux mux() {
    return mux;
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
    @SuppressWarnings("unchecked")
    T typed = (T) awaitComplete(decoder);
    return typed;
  }

  /** Sentinel returned by {@link #attemptDecode} / {@link #attemptItem} when nothing is ready. */
  private static final Object INCOMPLETE = new Object();

  /**
   * One non-blocking reassembly step: decode the next inbound message if the buffered bytes already
   * frame a complete one, else return {@link #INCOMPLETE}. Both {@link #receive} forms are exactly
   * this step under their wait loop. Caller must hold {@link #lock}.
   */
  /** True once this channel is closed (mux teardown or a framing error); lock-taking, cheap. */
  public boolean isClosed() {
    lock.lock();
    try {
      return closed;
    } finally {
      lock.unlock();
    }
  }

  private Object attemptDecode(CborDecoder<?> decoder) {
    // BEAN-AR-20260818-02: gate the decode on the incremental framer, so the decoder is entered
    // once
    // per message rather than once per arriving SDU. Bound the reader to the framed item
    // [readPos, frameEnd) so a decoder cannot read across the frame boundary into a pipelined SDU.
    while (true) {
      final boolean framed;
      try {
        framed = advanceFrame(MAX_CBOR_FRAME_DEPTH);
      } catch (MuxException framingError) {
        quarantine(framingError, readPos, writePos, "unframeable bytes buffered on the channel");
        closed = true;
        discardBuffered(); // HC58: an unframeable stream is never read again
        more.signalAll();
        throw framingError;
      }
      if (!framed) {
        return INCOMPLETE;
      }
      CborReader reader = new CborReader(bufSegment, readPos, frameEnd);
      try {
        Object message = decoder.decode(reader);
        readPos = (int) reader.position();
        compact(); // re-bases the framing cursor at the new readPos
        return message;
      } catch (CborUnderflowException needMoreBytes) {
        if (reader.position() < frameEnd) {
          throw quarantine(needMoreBytes, readPos, frameEnd, null);
        }
        // The framer had one complete CBOR item but this decoder wants more than one (or read past
        // the item's extent). Extend the frame by one further item and loop back to advanceFrame so
        // an already-buffered next item is framed and decoded immediately without missing a wakeup.
        try {
          requireOneMoreFramedItem();
        } catch (MuxException framingError) {
          quarantine(framingError, readPos, writePos, "unframeable bytes buffered on the channel");
          closed = true;
          discardBuffered(); // HC58: an unframeable stream is never read again
          more.signalAll();
          throw framingError;
        }
      } catch (RuntimeException decodeFailure) {
        // OWNER 2026-12-18: a message the decoder refuses is kept for analysis, whichever side of
        // the mini-protocol we are and whoever handles the exception.
        throw quarantine(decodeFailure, readPos, frameEnd, null);
      }
    }
  }

  /**
   * Quarantine {@code buf[from, to)} for {@code failure} and carry the receipt on it (see {@link
   * Quarantine}); returns {@code failure}. Never throws: the store swallows its own faults.
   */
  private <T extends RuntimeException> T quarantine(T failure, int from, int to, String note) {
    if (to <= from || from < 0 || to > buf.length) {
      return failure;
    }
    Quarantine q = Quarantine.installed();
    if (q.dir() == null) {
      return failure;
    }
    Quarantine.Receipt r =
        q.quarantine(
            new Quarantine.Item(
                protocolName(protocolId),
                responder ? "responder" : "initiator",
                mux.peerLabel(),
                null,
                Quarantine.messageTagOf(buf, from, to - from),
                failure,
                note),
            buf,
            from,
            to - from);
    if (r != null) {
      Quarantine.attachReceipt(failure, r);
    }
    return failure;
  }

  /** The mini-protocol's name for the quarantine: the N2N and N2C numbers are distinct. */
  static String protocolName(int id) {
    return switch (id) {
      case 0 -> "handshake";
      case 2 -> "chain-sync";
      case 3 -> "block-fetch";
      case 4 -> "tx-submission2";
      case 5 -> "local-chain-sync";
      case 6 -> "local-tx-submission";
      case 7 -> "local-state-query";
      case 8 -> "keep-alive";
      case 9 -> "local-tx-monitor";
      case 10 -> "peer-sharing";
      case 18 -> "leios-notify";
      case 19 -> "leios-fetch";
      default -> "protocol-" + id;
    };
  }

  /**
   * One non-blocking reassembly step for the lenient {@link #receiveItem} path: the raw bytes of
   * the next complete CBOR item, or {@link #INCOMPLETE}. Caller must hold {@link #lock}.
   */
  private Object attemptItem() {
    final boolean framed;
    try {
      framed = advanceFrame(MAX_CBOR_SCAN_DEPTH);
    } catch (MuxException framingError) {
      quarantine(framingError, readPos, writePos, "unframeable bytes buffered on the channel");
      closed = true;
      discardBuffered(); // HC58: an unframeable stream is never read again
      more.signalAll();
      throw framingError;
    }
    if (!framed) {
      return INCOMPLETE;
    }
    byte[] out = Arrays.copyOfRange(buf, readPos, frameEnd);
    readPos = frameEnd;
    compact(); // re-bases the framing cursor at the new readPos
    return out;
  }

  /**
   * Shared blocking-wait loop behind the untimed {@link #receive(CborDecoder)} and {@link
   * #receiveItem()}: repeatedly runs the reassembly step — {@link #attemptDecode} when {@code
   * decoderOrNull} is non-null, else {@link #attemptItem} — until it produces a complete
   * message/item, throwing if the channel closes first.
   *
   * @throws MuxException if the channel closes before a complete message/item arrives
   */
  private Object awaitComplete(CborDecoder<?> decoderOrNull) {
    lock.lock();
    try {
      while (true) {
        Object r = (decoderOrNull != null) ? attemptDecode(decoderOrNull) : attemptItem();
        if (r != INCOMPLETE) {
          return r;
        }
        if (closed) {
          throw MuxException.channelClosed(protocolId);
        }
        more.awaitUninterruptibly();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Shared blocking-wait loop behind the timed {@link #receive(CborDecoder, long)} and {@link
   * #receiveItem(long)}: as {@link #awaitComplete(CborDecoder)}, but bounded by an absolute
   * deadline {@code timeoutNanos} from now instead of waiting forever. Caller must have already
   * excluded {@code timeoutNanos <= 0}.
   *
   * @throws MuxException if the channel closes first, or no complete message/item arrives in time
   */
  private Object awaitComplete(CborDecoder<?> decoderOrNull, long timeoutNanos) {
    boolean interrupted = false;
    lock.lock();
    try {
      // Absolute deadline against the monotonic clock: re-arm the wait with the remaining budget on
      // every spurious wakeup / partial delivery, so the total wait is bounded by timeoutNanos.
      long deadline = System.nanoTime() + timeoutNanos;
      while (true) {
        Object r = (decoderOrNull != null) ? attemptDecode(decoderOrNull) : attemptItem();
        if (r != INCOMPLETE) {
          return r;
        }
        if (closed) {
          throw MuxException.channelClosed(protocolId);
        }
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new MuxException(
              "mux channel "
                  + protocolId
                  + " "
                  + (decoderOrNull != null ? "receive" : "receiveItem")
                  + " timed out after "
                  + (timeoutNanos / 1_000_000L)
                  + "ms with no complete inbound "
                  + (decoderOrNull != null ? "message" : "item")
                  + " (unresponsive peer)");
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

  /**
   * Test seam (package-private): perform exactly one reassembly step, without blocking — the step
   * {@link #receive} runs on each wakeup. Returns {@code true} when it produced a message. Lets a
   * regression drive reassembly deterministically, with no threads, and so pin how much decode work
   * a given SDU split costs (BEAN-AR-20260818-02).
   */
  boolean tryReceiveForTest(CborDecoder<?> decoder) {
    lock.lock();
    try {
      return attemptDecode(decoder) != INCOMPLETE;
    } finally {
      lock.unlock();
    }
  }

  /** Test seam (package-private): {@link #tryReceiveForTest} for the lenient item path. */
  boolean tryReceiveItemForTest() {
    lock.lock();
    try {
      return attemptItem() != INCOMPLETE;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Test seam (package-private): how many CBOR item heads the inbound framing has parsed on this
   * channel. The framing work a peer can buy per delivered byte is the whole of
   * BEAN-AR-20260818-02, and this counts it directly — for {@code n} items delivered one per SDU it
   * is {@code O(n)} once framing progress is kept across arrivals, and {@code O(n²)} while every
   * arrival restarts the scan from the beginning of the buffered prefix.
   */
  long cborHeadsScannedForTest() {
    lock.lock();
    try {
      return cborHeadsScanned;
    } finally {
      lock.unlock();
    }
  }

  private long cborHeadsScanned;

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
    @SuppressWarnings("unchecked")
    T typed = (T) awaitComplete(decoder, timeoutNanos);
    return typed;
  }

  // Called by the mux ingress thread.
  void deliver(byte[] data, int off, int len) {
    received.incrementAndGet();
    lastActivityNanos = System.nanoTime();
    lock.lock();
    try {
      if (closed) {
        dropAfterClose(len); // HC58: a closed channel is never read again
        return;
      }
      append(data, off, len);
      more.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /** HC58: count {@code len} bytes delivered to a closed channel; caller holds {@link #lock}. */
  private void dropAfterClose(int len) {
    droppedAfterClose += len;
    if (droppedAfterClose > maxMessageBytes) {
      throw new MuxException(
          "mux channel "
              + protocolId
              + " received "
              + droppedAfterClose
              + " bytes after it closed, exceeding "
              + maxMessageBytes
              + "; closing (the peer keeps writing to a finished mini-protocol)");
    }
  }

  /**
   * HC58: end this channel because its mini-protocol is finished on this connection while the
   * bearer stays up — a non-fatal responder that returned (BEAN-ADR-20260817-01). Marks the channel
   * closed, releases what it still buffers from the bearer's aggregate budget, and from now on
   * drops (and counts) whatever the peer still sends to it ({@link #droppedAfterClose}). Before
   * this, nothing closed such a channel: it kept buffering until its cap tore the whole bearer
   * down, and a quiet peer's parked bytes held the aggregate budget for the connection's life.
   * Idempotent; a blocked reader is woken and sees the channel closed.
   */
  public void retire() {
    lock.lock();
    try {
      closed = true;
      discardBuffered();
      more.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * HC58: drop every buffered byte of a channel nobody will read (retired, or ended by a framing
   * error) and release it from the aggregate budget. Caller holds {@link #lock}.
   */
  private void discardBuffered() {
    readPos = 0;
    writePos = 0;
    if (buf.length > BASELINE_BUF_BYTES) {
      buf = new byte[BASELINE_BUF_BYTES];
      bufSegment = MemorySegment.ofArray(buf);
    }
    resetFrame();
    int before = bufferedBytes;
    bufferedBytes = 0;
    if (mux != null && before != 0) {
      mux.addBufferedIngressBytes(-before);
      mux.noteDrained();
    }
  }

  /** Test seam (HC58): bytes dropped because they arrived after this channel closed. */
  long droppedAfterCloseForTest() {
    lock.lock();
    try {
      return droppedAfterClose;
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
    return (byte[]) awaitComplete(null);
  }

  /**
   * As {@link #receiveItem()} with a deadline (WP9): if no complete item arrives within {@code
   * timeoutNanos}, throw a {@link MuxException} instead of blocking forever — the bound a
   * short-lived targeted fetch needs against a peer that legitimately never replies (e.g. the
   * demo-fetch responder SKIPS the reply for an EB body it does not hold, #126). A non-positive
   * timeout delegates to the blocking form. Mirrors the timed {@link #receive(CborDecoder, long)}:
   * absolute monotonic deadline, interrupt remembered + restored on return.
   */
  public byte[] receiveItem(long timeoutNanos) {
    if (timeoutNanos <= 0) {
      return receiveItem();
    }
    return (byte[]) awaitComplete(null, timeoutNanos);
  }

  // ---- Incremental inbound framing (BEAN-AR-20260818-02) ---------------------------------------
  //
  // The reassembly buffer is framed ONCE, forward-only. Before this, every arriving SDU re-ran the
  // full CBOR decode (receive) or the full recursive item scan (receiveItem) over the ENTIRE
  // buffered prefix and discarded all of that progress on CborUnderflowException — there was no
  // incremental decode state at all. A peer that trickled one well-formed-but-incomplete message
  // therefore bought O(prefix) CPU per SDU, i.e. O(B²) for B buffered bytes, with B up to 462 kB
  // (ChainSync), 23 MB (BlockFetch) or 16 MiB (Leios / N2C). Unauthenticated, and multiplied across
  // the connection budget. The framer below keeps its cursor and its container stack across
  // arrivals, so a message costs O(its bytes) to frame however it is split, and the CBOR decoder is
  // entered once per message instead of once per SDU.
  //
  // The framer is the same LENIENT grammar the previous recursive scanner accepted (non-canonical
  // integer widths and all), just iterative and resumable — so it also removes the recursion a
  // hostile nesting depth used to drive.

  /**
   * Container-stack sentinel: an indefinite-length array / string, terminated by a break (0xFF).
   */
  private static final long INDEFINITE_ITEMS = -1L;

  /** Container-stack sentinel: an indefinite-length map — each round is a key/value PAIR. */
  private static final long INDEFINITE_PAIRS = -2L;

  /**
   * Nesting bound for the strict {@link #receive} framing path. Deliberately the {@code CborReader}
   * skip-stack bound (2^16): framing runs <em>ahead</em> of the decoder, so a tighter cap here
   * would reject messages the decoder itself accepts — a peer-visible narrowing this fix must not
   * make. The lenient {@link #receiveItem} path keeps its own, tighter {@link
   * #MAX_CBOR_SCAN_DEPTH}.
   */
  private static final int MAX_CBOR_FRAME_DEPTH = 1 << 16;

  /** Forward-only framing cursor into {@link #buf} (absolute; shifted whenever the buffer is). */
  private int framePos;

  /** Remaining item counts per open container; the sentinels above mark break-terminated ones. */
  private long[] frameStack = new long[BASELINE_FRAME_STACK];

  /**
   * Baseline depth of {@link #frameStack}, and the size {@link #resetFrame} shrinks an over-grown
   * one back to (N-SINK sub-point). The stack doubles up to {@code MAX_CBOR_FRAME_DEPTH + 1} = 65
   * 537 longs = 512 KiB and was never released, so one deeply nested message — which a peer sends
   * for free — left half a megabyte parked per channel for the life of the connection, multiplied
   * by the channels on the bearer. Sixteen levels covers every real Cardano message; a deeper one
   * simply re-grows, which is the same cost it paid the first time.
   */
  private static final int BASELINE_FRAME_STACK = 16;

  private int frameDepth;

  /** Absolute end offset of the framed item once one is complete, or -1 while still incomplete. */
  private int frameEnd = -1;

  /**
   * Whether {@link #frameStack} has been primed for the message that starts at {@link #readPos}.
   */
  private boolean frameStarted;

  /**
   * Re-base the framer on the message that now starts at {@link #readPos}, discarding its state.
   */
  private void resetFrame() {
    framePos = readPos;
    frameDepth = 0;
    frameEnd = -1;
    frameStarted = false;
    // N-SINK sub-point: release a stack a deep message grew (up to 512 KiB) rather than carrying it
    // for the life of the connection. Safe exactly here: the framer has no state to preserve — the
    // next message is framed from scratch.
    if (frameStack.length > BASELINE_FRAME_STACK) {
      frameStack = new long[BASELINE_FRAME_STACK];
    }
  }

  /** Test seam (package-private): the current depth of the framer's container stack (N-SINK). */
  int frameStackCapacityForTest() {
    lock.lock();
    try {
      return frameStack.length;
    } finally {
      lock.unlock();
    }
  }

  /** Shift the framing cursors by {@code delta} bytes, in step with a buffer compaction. */
  private void shiftFrame(int delta) {
    framePos -= delta;
    if (frameEnd >= 0) {
      frameEnd -= delta;
    }
  }

  /**
   * After a decoder reported underflow on an already-complete framed item: require one FURTHER
   * top-level item before the next decode attempt (a message that is more than one CBOR item). The
   * cursor stays where it is, so no byte is re-scanned.
   */
  private void requireOneMoreFramedItem() {
    frameEnd = -1;
    pushFrame(1, MAX_CBOR_FRAME_DEPTH);
  }

  private void pushFrame(long count, int maxDepth) {
    // frameDepth counts the top-level item requirement too, so `> maxDepth` here permits exactly
    // the
    // `maxDepth` nesting levels the previous recursive scanner did — no narrowing, no widening.
    if (frameDepth > maxDepth) {
      throw new MuxException("CBOR item exceeds lenient scanner nesting depth");
    }
    if (frameDepth == frameStack.length) {
      frameStack = Arrays.copyOf(frameStack, Math.min(frameStack.length * 2, maxDepth + 1));
    }
    frameStack[frameDepth++] = count;
  }

  /**
   * Resume framing the message at {@link #readPos} over the bytes buffered so far. Returns {@code
   * true} once a complete CBOR item is framed — {@link #frameEnd} then holds its end offset — and
   * {@code false} when more bytes are needed, having consumed no more than the newly arrived ones.
   * Caller must hold {@link #lock}.
   *
   * @throws MuxException on ill-formed CBOR, an unsatisfiable length/count, or excess nesting
   */
  private boolean advanceFrame(int maxDepth) {
    if (frameEnd >= 0) {
      return true; // already framed, not yet consumed
    }
    if (!frameStarted) {
      framePos = readPos;
      frameDepth = 0;
      pushFrame(1, maxDepth); // one top-level item wanted
      frameStarted = true;
    }
    int p = framePos;
    final int limit = writePos;
    while (frameDepth > 0) {
      long remaining = frameStack[frameDepth - 1];
      if (remaining == 0) {
        frameDepth--; // this container is complete
        continue;
      }
      if (remaining == INDEFINITE_ITEMS || remaining == INDEFINITE_PAIRS) {
        if (p >= limit) {
          framePos = p;
          return false;
        }
        if ((buf[p] & 0xFF) == 0xFF) {
          p++; // consume the break
          frameDepth--;
          continue;
        }
        // Not a break: one more element (a key/value pair for an indefinite map) is due.
        pushFrame(remaining == INDEFINITE_PAIRS ? 2 : 1, maxDepth);
        continue;
      }

      // --- one item head, at p ---
      int q = p;
      if (q >= limit) {
        framePos = p;
        return false;
      }
      cborHeadsScanned++;
      int ib = buf[q++] & 0xFF;
      int major = ib >>> 5;
      int ai = ib & 0x1F;
      long arg = 0;
      boolean indefinite = ai == 31;
      if (!indefinite) {
        if (ai == 28 || ai == 29 || ai == 30) {
          throw new MuxException("reserved CBOR additional-info " + ai + " in lenient scan");
        }
        if (ai < 24) {
          arg = ai;
        } else {
          int width =
              switch (ai) {
                case 24 -> 1;
                case 25 -> 2;
                case 26 -> 4;
                default -> 8;
              };
          if (q + width > limit) {
            framePos = p; // re-parse this 1..9-byte head next time: O(1), never the whole prefix
            return false;
          }
          arg = beLong(buf, q, width);
          q += width;
        }
      }
      // Majors 2..5 use the argument as a LENGTH/COUNT, so a value ≥ 2^63 can never be satisfied —
      // an unsatisfiable protocol bomb, rejected rather than parked forever waiting for more bytes.
      // A definite string's payload must additionally be fully buffered before the item counts as
      // consumed. Every check that can fail runs BEFORE the container stack is mutated, so a
      // resumed
      // scan sees exactly the state it left behind.
      if (!indefinite && (major == 2 || major == 3)) {
        if (arg < 0
            || arg > maxMessageBytes
            || q + arg < 0
            || (long) (q - readPos) + arg > maxMessageBytes) {
          throw new MuxException(
              String.format(
                  "mux channel 0x%04x CBOR string length %d exceeds %d-byte limit",
                  protocolId, arg, maxMessageBytes));
        }
        if (arg > limit - q) {
          framePos = p;
          return false;
        }
        q = (int) (q + arg);
      }
      if (!indefinite && (major == 4 || major == 5)) {
        if (arg < 0) {
          throw new MuxException("CBOR length/count exceeds signed 64-bit scanner bound");
        }
        if (major == 5 && arg > Long.MAX_VALUE / 2) {
          throw new MuxException("CBOR map pair count exceeds scanner bound");
        }
        long minItemBytes = major == 5 ? 2L * arg : arg;
        if (minItemBytes > maxMessageBytes
            || (long) (q - readPos) + minItemBytes > maxMessageBytes) {
          throw new MuxException(
              String.format(
                  "mux channel 0x%04x CBOR container count %d exceeds %d-byte limit",
                  protocolId, arg, maxMessageBytes));
        }
      }
      if (indefinite && major != 2 && major != 3 && major != 4 && major != 5) {
        throw new MuxException("unexpected break/indefinite (major " + major + ") in scan");
      }

      // Committed: this item's own bytes are consumed; its children (if any) are pushed.
      frameStack[frameDepth - 1] = remaining - 1;
      p = q;
      if (indefinite) {
        pushFrame(major == 5 ? INDEFINITE_PAIRS : INDEFINITE_ITEMS, maxDepth);
      } else if (major == 4) {
        pushFrame(arg, maxDepth); // array: `arg` items
      } else if (major == 5) {
        pushFrame(2 * arg, maxDepth); // map: `arg` key/value pairs
      } else if (major == 6) {
        pushFrame(1, maxDepth); // tag, then one tagged item
      }
      // majors 0, 1, 7: value-only — the argument IS the value (a full uint64 bitmap is legal on
      // the
      // live Leios wire), nothing further follows.
    }
    framePos = p;
    frameEnd = p;
    return true;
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
        shiftFrame(readPos); // keep the framing cursor on the same bytes it had reached
        writePos -= readPos;
        readPos = 0;
      }
      if (writePos + len > buf.length) {
        int cap = buf.length;
        while (cap < writePos + len) {
          cap <<= 1;
        }
        buf = Arrays.copyOf(buf, Math.min(cap, maxMessageBytes));
        bufSegment = MemorySegment.ofArray(buf);
      }
    }
    System.arraycopy(data, off, buf, writePos, len);
    writePos += len;
    int before = bufferedBytes;
    bufferedBytes = reportedBufferedBytes(); // N-SINK/W50: publish backing-aware, see field doc
    if (mux != null) {
      mux.addBufferedIngressBytes((long) bufferedBytes - before);
    }
  }

  /**
   * N-SINK: the un-decoded bytes this channel is holding right now — the term the bearer's
   * aggregate ingress budget sums. A lock-free read of a value published under {@link #lock}, so
   * the ingress loop can total every channel on the bearer per SDU without contending with the
   * reader threads draining them.
   */
  int bufferedBytes() {
    return bufferedBytes;
  }

  /**
   * Called after a message has been consumed: keep the active window compact and re-base the
   * incremental framer (BEAN-AR-20260818-02) on whatever message now starts at {@link #readPos}.
   */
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
        bufSegment = MemorySegment.ofArray(buf);
      }
    } else if (buf.length > SHRINK_THRESHOLD) {
      // C27: a tail remains but the array is over-grown. Sliding in place would keep the whole
      // high-water array alive while bufferedBytes (all the bearer's aggregate budget sums) reads
      // only the tail. Copy the tail into a right-sized array instead; append regrows on demand —
      // but only when the tail is small enough that the copy pays off: an unconsumed tail above
      // the threshold AND above half the buffer keeps its array (shrinking now would copy
      // megabytes just to regrow on the next append).
      int tail = writePos - readPos;
      if (tail <= SHRINK_THRESHOLD || tail <= (buf.length >>> 1)) {
        byte[] fresh = new byte[Math.max(tail, BASELINE_BUF_BYTES)];
        System.arraycopy(buf, readPos, fresh, 0, tail);
        buf = fresh;
        bufSegment = MemorySegment.ofArray(buf);
        writePos = tail;
        readPos = 0;
      }
    } else if (readPos >= COMPACT_THRESHOLD) {
      System.arraycopy(buf, readPos, buf, 0, writePos - readPos);
      writePos -= readPos;
      readPos = 0;
    }
    int before = bufferedBytes;
    bufferedBytes = reportedBufferedBytes(); // N-SINK/W50: publish backing-aware, see field doc
    resetFrame(); // the framed item is gone; frame the next message from the new readPos
    // NET3-1: the drain above lowered this bearer's backlog without a new inbound SDU, so the
    // ingress loop will not report it — release the drained bytes from the node-wide budget now.
    // A no-op unless the Bearer [REDACTED] a shared budget; lock-safe (see Mux#noteDrained). The
    // null
    // guard keeps the established unit-test seam (channels built with a null mux).
    if (mux != null) {
      mux.addBufferedIngressBytes((long) bufferedBytes - before);
      mux.noteDrained();
    }
  }
}
