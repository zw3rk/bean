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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (N-SINK, adversarial review 2026-09-21) — <b>~119 MiB of never-drained mux reassembly
 * per inbound N2N connection</b>.
 *
 * <p>Every reassembly cap was per CHANNEL. A peer does not have to stop at one: the ten ids an N2N
 * bearer admits, in two directions, summed to about 119 MiB parked one byte below each cap and held
 * open with a KeepAlive inside the 300 s steady-state read timeout. At the per-IP cap that is 3.8 GB
 * from one source; in the documented reverse-SSH topology — where the per-IP cap is deliberately
 * waived because every inbound peer terminates on 127.0.0.1 — one source is bounded only by the
 * global connection cap, about 30 GB.
 *
 * <p>Two of the three bounds live here (the third, an allowlist taken from the responders actually
 * started, is a listener concern and is pinned on the relay side):
 *
 * <ul>
 *   <li>a per-BEARER aggregate on un-decoded bytes, which holds however the peer spreads the load
 *       and, being per connection, needs no per-source accounting — so it applies identically to a
 *       peer on its own address and to the whole loopback-collapsed inbound surface;
 *   <li>an M-bit direction check, so an SDU addressed to a direction this bearer does not serve is
 *       a framing violation rather than a channel nobody will ever read.
 * </ul>
 *
 * <p>Plus the sub-point: the framer's container stack grew to 512 KiB and was never released.
 */
final class Regression_n_sink_bearer_ingress_aggregate {

  /** BlockFetch (23 MiB cap), LeiosFetch and LeiosVotes (16 MiB each) — none reached below. */
  private static final int[] SPREAD_IDS = {3, 18, 19};

  private static final int SDU_PAYLOAD = 12288;

  /**
   * One SDU payload: a single well-formed CBOR byte string filling the whole SDU, so a draining
   * reader consumes exactly one item per SDU (an all-zero payload would be 12 288 separate items and
   * would turn the drain test into a race between the reader and a zero-cost producer).
   */
  private static byte[] cborFillerItem() {
    byte[] out = new byte[SDU_PAYLOAD];
    int contentLen = SDU_PAYLOAD - 5;
    out[0] = 0x5A; // byte string, 4-byte length
    out[1] = (byte) (contentLen >>> 24);
    out[2] = (byte) (contentLen >>> 16);
    out[3] = (byte) (contentLen >>> 8);
    out[4] = (byte) contentLen;
    return out;
  }

  /**
   * A bearer that feeds SDUs for {@link #SPREAD_IDS} round-robin, for ever, then blocks. It counts
   * the payload bytes it has handed over, so a test can compare where the mux stopped against the
   * caps that did NOT stop it.
   */
  private static final class FloodBearer implements MuxBearer {
    private final CountDownLatch closed = new CountDownLatch(1);
    private final byte[] payload = cborFillerItem();
    private final java.util.concurrent.Semaphore credits;
    private final boolean fromResponder;
    private byte[] pending = new byte[0];
    private int pendingPos;
    private int nextId;
    private volatile long deliveredBytes;
    private final int[] perChannel = new int[32];
    private volatile boolean safetyTripped;

    /** {@code credits} paces the producer (a drained bearer); {@code null} floods unthrottled. */
    FloodBearer(boolean fromResponder, java.util.concurrent.Semaphore credits) {
      this.fromResponder = fromResponder;
      this.credits = credits;
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      int written = 0;
      while (written < len) {
        if (pendingPos == pending.length) {
          if (credits != null) {
            try {
              credits.acquire(); // a paced peer: never more in flight than the reader has drained
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
              throw new MuxException("paced bearer interrupted");
            }
          }
          int id = SPREAD_IDS[nextId++ % SPREAD_IDS.length];
          byte[] header = new SduHeader(0, id, fromResponder, payload.length).encode();
          pending = new byte[header.length + payload.length];
          System.arraycopy(header, 0, pending, 0, header.length);
          System.arraycopy(payload, 0, pending, header.length, payload.length);
          pendingPos = 0;
          deliveredBytes += payload.length;
          perChannel[id] += payload.length;
          if (deliveredBytes > 256L << 20) {
            // Runaway guard: if no bound fires, stop before exhausting the heap — and RECORD it,
            // so a teardown caused by this guard can never read as the fix working.
            safetyTripped = true;
            throw new MuxException("flood bearer exceeded its own safety limit — no bound fired");
          }
        }
        int n = Math.min(len - written, pending.length - pendingPos);
        System.arraycopy(pending, pendingPos, dst, off + written, n);
        pendingPos += n;
        written += n;
      }
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.countDown();
    }

    boolean awaitClose(long millis) throws InterruptedException {
      return closed.await(millis, TimeUnit.MILLISECONDS);
    }
  }

  /** A bearer serving exactly one crafted SDU header, then blocking until close (an idle peer). */
  private static final class OneFrameBearer implements MuxBearer {
    private final byte[] data;
    private int pos;
    private final CountDownLatch closed = new CountDownLatch(1);

    OneFrameBearer(byte[] data) {
      this.data = data;
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      if (pos + len > data.length) {
        try {
          closed.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new MuxException("bearer drained");
      }
      System.arraycopy(data, pos, dst, off, len);
      pos += len;
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.countDown();
    }

    boolean awaitClose(long millis) throws InterruptedException {
      return closed.await(millis, TimeUnit.MILLISECONDS);
    }
  }

  /**
   * <b>−</b> The headline, against the PRODUCTION constant. A peer spreads its flood across three
   * channels whose own caps are 23 MiB, 16 MiB and 16 MiB — 55 MiB in total, and before the fix it
   * could park all of it (plus the other ids, plus the whole M=1 side). The bearer must tear down at
   * the aggregate instead, with every individual channel still comfortably under its own cap: that
   * is what proves the AGGREGATE is what fired, and not one of the caps that already existed.
   */
  @Test
  @Timeout(120)
  @DisplayName("N-SINK: a flood spread across channels is stopped by the per-bearer aggregate")
  void aFloodSpreadAcrossChannelsIsStoppedByTheAggregate() throws Exception {
    // W50: M=1 below — the peer RESPONDS on 3/18/19 onto our initiator channels (large reply
    // caps). As M=0 requests the responder caps (80 KiB / 64 KiB / 512 KiB) would fire first.
    FloodBearer bearer = new FloodBearer(true, null);
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
    mux.start();

    assertTrue(
        bearer.awaitClose(90_000),
        "the bearer must be torn down by the aggregate budget; it delivered "
            + bearer.deliveredBytes
            + " bytes and was still going");

    assertTrue(
        !bearer.safetyTripped,
        "the bearer's own runaway guard stopped the flood, not the aggregate budget — no bound"
            + " fired");
    long delivered = bearer.deliveredBytes;
    long budget = Mux.DEFAULT_MAX_INGRESS_BUFFERED_BYTES;
    // W50: the aggregate sums backing-aware reported bytes (a >1 MiB array charges its full
    // length), so the trip lands at fewer DELIVERED bytes than the budget — the reported total
    // is what passed the budget, and is what must be shown past it.
    assertTrue(
        mux.bufferedIngressBytes() > budget,
        "the reported backlog must actually have PASSED the budget before being cut — otherwise"
            + " the bound is not what stopped it (reported "
            + mux.bufferedIngressBytes()
            + ", delivered "
            + delivered
            + ", budget "
            + budget
            + ")");
    assertTrue(
        delivered <= budget + 4L * SDU_PAYLOAD,
        "and it must be cut at the budget, not far past it (delivered " + delivered + ")");

    // The decisive check: no single channel came near its OWN cap, so only the aggregate can have
    // fired. Without this the test would pass just as well on the pre-fix code once BlockFetch's
    // 23 MiB per-channel cap tripped.
    for (int id : SPREAD_IDS) {
      int cap = MuxChannel.ingressCapFor(id);
      assertTrue(
          bearer.perChannel[id] < cap,
          "channel "
              + id
              + " held "
              + bearer.perChannel[id]
              + " bytes, at or over its own "
              + cap
              + "-byte cap — the per-channel bound fired, not the aggregate");
    }
  }

  /**
   * <b>+</b> A bearer whose channels are DRAINED carries far more than the aggregate without ever
   * tripping it: the bound is on backlog, not on throughput. Without this the fix could be a
   * throughput cap on every long-lived connection.
   */
  @Test
  @Timeout(60)
  @DisplayName("N-SINK: a drained bearer carries well past the aggregate without tripping it")
  void aDrainedBearerIsNotThrottled() throws Exception {
    // A tiny aggregate, and a PACED peer: it may only have a few SDUs in flight ahead of the
    // reader, exactly as a real peer bounded by its own protocol windows is. The point is that
    // draining keeps the BACKLOG near zero however much flows through.
    java.util.concurrent.Semaphore credits = new java.util.concurrent.Semaphore(4);
    FloodBearer bearer = new FloodBearer(true, credits);
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS).maxIngressBufferedBytes(256 * 1024);
    for (int id : SPREAD_IDS) {
      MuxChannel channel = mux.channel(id); // W50: M=1 peer responses land here (see flood test)
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  while (true) {
                    channel.receiveItem();
                    credits.release();
                  }
                } catch (RuntimeException done) {
                  // channel closed at teardown
                }
              });
    }
    mux.start();
    try {
      // Carry sixteen times the aggregate. If the bound were on throughput rather than backlog the
      // bearer would already be closed.
      long target = 16L * 256 * 1024;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (bearer.deliveredBytes < target && !mux.isClosed() && System.nanoTime() < deadline) {
        Thread.sleep(5);
      }
      assertTrue(!mux.isClosed(), "a drained bearer must not be torn down by the backlog bound");
      assertTrue(
          bearer.deliveredBytes >= target,
          "a drained bearer must keep carrying; it stopped at " + bearer.deliveredBytes);
    } finally {
      mux.close();
    }
  }

  /**
   * <b>−</b> An SDU whose M-bit names a direction this bearer does not serve is a framing violation.
   * On a responder-only bearer an M=1 SDU addresses an initiator channel nothing here reads — the
   * other ~55 MiB of the finding.
   */
  @Test
  @Timeout(30)
  @DisplayName("N-SINK: a responder-only bearer refuses an SDU from the responder direction")
  void aResponderOnlyBearerRefusesAnMbitOneSdu() throws Exception {
    // A 4-byte payload we never supply: before the fix the SDU was still ROUTED (to an initiator
    // channel nothing here reads) and the bearer stayed open waiting for the rest — which is the
    // sink. The assertion is therefore on the BEARER being torn down, not on a channel read, which
    // on the unfixed path would simply block for ever.
    byte[] header = new SduHeader(0, MiniProtocolId.CHAIN_SYNC.number(), true, 4).encode();
    OneFrameBearer bearer = new OneFrameBearer(header);
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
    mux.servedRole(Mux.ServedRole.RESPONDER);
    mux.start();
    assertTrue(
        bearer.awaitClose(10_000),
        "an M=1 SDU on a responder-only bearer must tear the connection down");
    assertTrue(mux.isClosed(), "and the mux must report itself closed");
  }

  /** <b>+</b> The same bearer still accepts the direction it DOES serve. */
  @Test
  @Timeout(30)
  @DisplayName("N-SINK: a responder-only bearer still accepts the peer's M=0 requests")
  void aResponderOnlyBearerStillAcceptsMbitZero() {
    byte[] header = new SduHeader(0, MiniProtocolId.CHAIN_SYNC.number(), false, 1).encode();
    byte[] frame = new byte[header.length + 1];
    System.arraycopy(header, 0, frame, 0, header.length);
    frame[header.length] = 0x07; // CBOR unsigned 7 — one complete item
    Mux mux = new Mux(new OneFrameBearer(frame), 0, Mux.N2N_PROTOCOLS);
    mux.servedRole(Mux.ServedRole.RESPONDER);
    MuxChannel responder = mux.responderChannel(MiniProtocolId.CHAIN_SYNC);
    mux.start();
    long got = responder.receive(r -> r.readUInt());
    assertEquals(7L, got, "the served direction is unaffected");
    mux.close();
  }

  /** <b>+</b> BOTH (the default, and every trusted duplex bearer) is unchanged. */
  @Test
  @Timeout(30)
  @DisplayName("N-SINK: the default served role admits both directions, as before")
  void theDefaultRoleAdmitsBothDirections() {
    byte[] header = new SduHeader(0, MiniProtocolId.CHAIN_SYNC.number(), true, 1).encode();
    byte[] frame = new byte[header.length + 1];
    System.arraycopy(header, 0, frame, 0, header.length);
    frame[header.length] = 0x09;
    Mux mux = new Mux(new OneFrameBearer(frame), 0, Mux.N2N_PROTOCOLS);
    MuxChannel initiator = mux.channel(MiniProtocolId.CHAIN_SYNC);
    mux.start();
    long got = initiator.receive(r -> r.readUInt());
    assertEquals(9L, got, "an outbound client is unchanged");
    mux.close();
  }

  /**
   * Sub-point: the framer's container stack doubles as a message nests — up to 65 537 longs, half a
   * megabyte — and was never released, so one deep message, free for a peer to send, parked that
   * much per channel for the life of the connection.
   *
   * <p>The message is delivered in two parts so the growth itself is observed: after the incomplete
   * prefix the stack is provably larger than baseline, and after the message completes and is
   * consumed it is provably back. Asserting only the final size would pass on code that never grew
   * the stack at all.
   */
  @Test
  @Timeout(30)
  @DisplayName("N-SINK: the framer's container stack is released after the message it grew for")
  void theFrameStackIsReleasedAfterADeepMessage() {
    MuxChannel channel = new MuxChannel(null, 2, true, MuxChannel.MAX_MESSAGE_BYTES);
    int depth = 400; // under the lenient path's own MAX_CBOR_SCAN_DEPTH (512)
    byte[] nested = new byte[depth + 1];
    for (int i = 0; i < depth; i++) {
      nested[i] = (byte) 0x81; // array(1)
    }
    nested[depth] = 0x00; // the innermost value

    int baseline = channel.frameStackCapacityForTest();

    // Everything but the innermost value: the framer opens `depth` containers and parks, growing
    // its stack and keeping it (a resumed scan must not lose its state).
    channel.deliver(nested, 0, depth);
    assertThrows(
        MuxException.class,
        () -> channel.receiveItem(TimeUnit.MILLISECONDS.toNanos(50)),
        "an incomplete item times out rather than completing");
    int grown = channel.frameStackCapacityForTest();
    assertTrue(
        grown > baseline,
        "the nesting must actually have grown the stack (" + grown + " vs " + baseline + ")");

    channel.deliver(nested, depth, 1);
    byte[] item = channel.receiveItem();

    assertEquals(nested.length, item.length, "the deep item is framed and returned whole");
    assertEquals(
        baseline,
        channel.frameStackCapacityForTest(),
        "the stack a deep message grew must be released once that message is consumed");
  }
}
