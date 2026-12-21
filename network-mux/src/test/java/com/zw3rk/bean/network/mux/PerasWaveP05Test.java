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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Wave P0.5 gate: N2N mini-protocol 16/17 collision resolution. Peras reserves 16/17, upstream
 * demo Leios keeps 18/19, bean-local Leios moves to 0x4C01..0x4C04; Peras ingress caps and the
 * 4-tier egress order are pinned; an SDU on 16/17 without negotiated perasSupport is a fatal
 * protocol violation (fail-closed), and is delivered once it was negotiated.
 */
final class PerasWaveP05Test {

  @Test
  void protocolIdsAreRenumberedAndReserved() {
    assertEquals(16, MiniProtocolId.PERAS_CERT.number());
    assertEquals(17, MiniProtocolId.PERAS_VOTE.number());
    assertEquals(18, MiniProtocolId.DEMO_LEIOS_NOTIFY.number());
    assertEquals(19, MiniProtocolId.DEMO_LEIOS_FETCH.number());
    assertEquals(0x4C01, MiniProtocolId.LEIOS_ANNOUNCE.number());
    assertEquals(0x4C02, MiniProtocolId.LEIOS_BLOCK_NOTIFY.number());
    assertEquals(0x4C03, MiniProtocolId.LEIOS_FETCH.number());
    assertEquals(0x4C04, MiniProtocolId.LEIOS_VOTES.number());
    Set<Integer> numbers = new HashSet<>();
    for (MiniProtocolId id : MiniProtocolId.values()) {
      assertTrue(id.number() >= 0 && id.number() <= 0x7FFF, id + " fits the 15-bit SDU field");
      assertTrue(numbers.add(id.number()), id + " duplicates protocol number " + id.number());
    }
    // The N2N bearer admits all three families (Peras subject to negotiation, see below).
    for (int id : new int[] {16, 17, 18, 19, 0x4C01, 0x4C02, 0x4C03, 0x4C04}) {
      assertTrue(Mux.N2N_PROTOCOLS.contains(id), "N2N_PROTOCOLS must contain " + id);
    }
  }

  @Test
  void perasIngressCapsMatchUpstreamQueues() {
    assertEquals(220_000, MuxChannel.ingressCapFor(MiniProtocolId.PERAS_CERT.number()));
    assertEquals(55_000, MuxChannel.ingressCapFor(MiniProtocolId.PERAS_VOTE.number()));
    // Demo Leios and bean-local Leios keep the generous blanket cap.
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(MiniProtocolId.DEMO_LEIOS_NOTIFY.number()));
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(MiniProtocolId.DEMO_LEIOS_FETCH.number()));
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(MiniProtocolId.LEIOS_FETCH.number()));
  }

  @Test
  void egressPriorityOrdersKeepAliveChainSyncAbovePerasAboveBulk() {
    assertTrue(
        EgressPriority.of(MiniProtocolId.KEEP_ALIVE.number()).ordinal()
                < EgressPriority.of(MiniProtocolId.PERAS_CERT.number()).ordinal()
            && EgressPriority.of(MiniProtocolId.PERAS_CERT.number()).ordinal()
                < EgressPriority.of(MiniProtocolId.BLOCK_FETCH.number()).ordinal()
            && EgressPriority.of(MiniProtocolId.BLOCK_FETCH.number()).ordinal()
                < EgressPriority.of(MiniProtocolId.TX_SUBMISSION2.number()).ordinal(),
        "KeepAlive/ChainSync > Peras > BlockFetch > TxSub");
    assertTrue(
        EgressPriority.of(MiniProtocolId.PERAS_VOTE.number()).ordinal()
            < EgressPriority.of(MiniProtocolId.DEMO_LEIOS_FETCH.number()).ordinal(),
        "PerasVote > DemoLeiosFetch (bulk EB)");
    assertEquals(
        EgressPriority.ELEVATED, EgressPriority.of(MiniProtocolId.PERAS_VOTE.number()));
    assertEquals(
        EgressPriority.PERAS_CERT, EgressPriority.of(MiniProtocolId.PERAS_CERT.number()));
    assertTrue(
        EgressPriority.of(MiniProtocolId.PERAS_CERT.number()).ordinal()
            < EgressPriority.of(MiniProtocolId.PERAS_VOTE.number()).ordinal(),
        "PerasCert ahead of PerasVote, so a vote flood cannot starve the round cert");
  }

  @Test
  void egressPolicyUnchargedSetsFollowTheRenumbering() {
    assertEquals(Set.of(8, 18), EgressPolicy.UNCHARGED_DEMO_WIRE);
    assertEquals(Set.of(8, 0x4C01, 0x4C02, 0x4C04), EgressPolicy.UNCHARGED_CIP_WIRE);
    assertFalse(EgressPolicy.UNCHARGED_CIP_WIRE.contains(16), "PerasCert is charged");
    assertFalse(EgressPolicy.UNCHARGED_CIP_WIRE.contains(17), "PerasVote is charged");
    assertFalse(EgressPolicy.UNCHARGED_DEMO_WIRE.contains(19), "demo fetch stays charged");
  }

  /** A bearer serving crafted frames, then blocking until closed (mirrors MuxProtocolGuardTest). */
  private static final class FrameBearer implements MuxBearer {
    private final byte[] data;
    private int pos;
    private final CountDownLatch closed = new CountDownLatch(1);

    FrameBearer(byte[] data) {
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
        throw new MuxException("bearer closed");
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

    boolean awaitClosed(long timeout, TimeUnit unit) throws InterruptedException {
      return closed.await(timeout, unit);
    }
  }

  private static byte[] frame(int protocolId, byte[] payload) {
    return frame(protocolId, payload, false);
  }

  private static byte[] frame(int protocolId, byte[] payload, boolean fromResponder) {
    byte[] header = new SduHeader(0, protocolId, fromResponder, payload.length).encode();
    byte[] framed = new byte[header.length + payload.length];
    System.arraycopy(header, 0, framed, 0, header.length);
    System.arraycopy(payload, 0, framed, header.length, payload.length);
    return framed;
  }

  private static byte[] concat(byte[]... parts) {
    int length = 0;
    for (byte[] part : parts) {
      length += part.length;
    }
    byte[] joined = new byte[length];
    int pos = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, joined, pos, part.length);
      pos += part.length;
    }
    return joined;
  }

  private static Mux muxServing(byte[] framed, boolean perasAccepted) {
    Mux mux = new Mux(new FrameBearer(framed), 0, Mux.N2N_PROTOCOLS);
    mux.acceptedPerasSupport(perasAccepted);
    return mux;
  }

  @Test
  @Timeout(10)
  void sduOnPerasChannelsWithoutNegotiationTearsDownTheConnection() throws InterruptedException {
    for (int protocolId : new int[] {16, 17}) {
      FrameBearer bearer =
          new FrameBearer(frame(protocolId, new CborWriter().writeUInt(42).toByteArray()));
      Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
      assertFalse(mux.acceptedPerasSupport(), "perasSupport defaults to not negotiated");
      MuxChannel probe = mux.channel(MiniProtocolId.CHAIN_SYNC);
      mux.start();
      assertThrows(
          MuxException.class,
          () -> probe.receive(r -> r.readUInt()),
          "SDU on " + protocolId + " without negotiated perasSupport must disconnect");
      assertTrue(bearer.awaitClosed(5, TimeUnit.SECONDS), "teardown closes the bearer");
      mux.close();
    }
  }

  @Test
  @Timeout(10)
  void sduOnPerasChannelsIsDeliveredOnceNegotiated() {
    byte[] payload = new CborWriter().writeUInt(42).toByteArray();
    Mux mux = muxServing(frame(16, payload), true);
    try {
      MuxChannel channel = mux.responderChannel(MiniProtocolId.PERAS_CERT);
      mux.start();
      long received = channel.receive(r -> r.readUInt());
      assertEquals(42L, received);
    } finally {
      mux.close();
    }
  }

  @Test
  @Timeout(10)
  void perasSduIsDeliveredOnDefaultMuxWhenNegotiatedAndRefusedWhenNot()
      throws InterruptedException {
    // HIGH-1: a default new Mux(bearer) (allowedProtocols == null, the Mux.connectTcp path)
    // must deliver negotiated Peras 16/17 SDUs and refuse them fail-closed when unnegotiated.
    byte[] payload = new CborWriter().writeUInt(42).toByteArray();
    Mux negotiated = new Mux(new FrameBearer(frame(17, payload)), 0);
    negotiated.acceptedPerasSupport(true);
    try {
      MuxChannel channel = negotiated.responderChannel(MiniProtocolId.PERAS_VOTE);
      negotiated.start();
      long received = channel.receive(r -> r.readUInt());
      assertEquals(42L, received);
    } finally {
      negotiated.close();
    }
    FrameBearer refusedBearer = new FrameBearer(frame(17, payload));
    Mux unnegotiated = new Mux(refusedBearer, 0);
    try {
      assertFalse(unnegotiated.acceptedPerasSupport(), "perasSupport defaults to not negotiated");
      MuxChannel probe = unnegotiated.channel(MiniProtocolId.CHAIN_SYNC);
      unnegotiated.start();
      assertThrows(
          MuxException.class,
          () -> probe.receive(r -> r.readUInt()),
          "unnegotiated Peras SDU on a default mux must disconnect");
      assertTrue(refusedBearer.awaitClosed(5, TimeUnit.SECONDS), "teardown closes the bearer");
    } finally {
      unnegotiated.close();
    }
  }

  @Test
  @Timeout(10)
  void provisionalPerasAdmittedAfterResponderHandshakeSduBackToBack() {
    // HIGH-2 (1): back-to-back responder proto-0 + proto-16 SDUs during the provisional
    // window are admitted and finalize cleanly when agreed (no false-positive teardown).
    byte[] handshake = new CborWriter().writeUInt(1).toByteArray();
    byte[] payload = new CborWriter().writeUInt(42).toByteArray();
    FrameBearer bearer =
        new FrameBearer(concat(frame(0, handshake, true), frame(16, payload, false)));
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
    mux.provisionalPerasSupport(true);
    try {
      MuxChannel channel = mux.responderChannel(MiniProtocolId.PERAS_CERT);
      mux.start();
      long received = channel.receive(r -> r.readUInt());
      assertEquals(42L, received);
      awaitUntil("provisional Peras SDU recorded", mux::perasSduDuringProvisional);
      assertFalse(mux.perasSduBeforeHandshakeAccept());
      assertFalse(mux.finalizePerasSupport(true), "agreed=true after response: no violation");
      assertTrue(mux.acceptedPerasSupport());
      assertFalse(mux.provisionalPerasSupport());
    } finally {
      mux.close();
    }
  }

  @Test
  @Timeout(10)
  void wrongDirectionHandshakeSduDoesNotArmProvisionalPeras() throws InterruptedException {
    // HIGH-2 (2): an M=0 proto-0 SDU must not flip handshakeResponseSeen, so the following
    // proto-16 SDU is rejected immediately instead of slipping into the provisional window.
    byte[] handshake = new CborWriter().writeUInt(1).toByteArray();
    byte[] payload = new CborWriter().writeUInt(42).toByteArray();
    FrameBearer bearer =
        new FrameBearer(concat(frame(0, handshake, false), frame(16, payload, false)));
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
    mux.provisionalPerasSupport(true);
    try {
      MuxChannel probe = mux.channel(MiniProtocolId.CHAIN_SYNC);
      mux.start();
      assertThrows(MuxException.class, () -> probe.receive(r -> r.readUInt()));
      assertTrue(mux.perasSduBeforeHandshakeAccept(), "pre-accept Peras SDU recorded");
      assertTrue(bearer.awaitClosed(5, TimeUnit.SECONDS), "teardown closes the bearer");
    } finally {
      mux.close();
    }
  }

  @Test
  @Timeout(10)
  void fragmentedHandshakeWithInterleavedPerasSduIsRejected() throws InterruptedException {
    // HIGH-2 (3): fragment 1 flips handshakeResponseSeen, but a proto-17 SDU interleaved
    // before fragment 2 is a violation — the second proto-0 SDU rejects immediately.
    byte[] fragment = new CborWriter().writeUInt(1).toByteArray();
    byte[] payload = new CborWriter().writeUInt(42).toByteArray();
    FrameBearer bearer =
        new FrameBearer(
            concat(frame(0, fragment, true), frame(17, payload, false), frame(0, fragment, true)));
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
    mux.provisionalPerasSupport(true);
    try {
      MuxChannel probe = mux.channel(MiniProtocolId.CHAIN_SYNC);
      mux.start();
      assertThrows(MuxException.class, () -> probe.receive(r -> r.readUInt()));
      assertTrue(mux.perasSduBeforeHandshakeAccept(), "interleaved Peras SDU recorded");
      assertTrue(bearer.awaitClosed(5, TimeUnit.SECONDS), "teardown closes the bearer");
    } finally {
      mux.close();
    }
  }

  @Test
  @Timeout(10)
  void preAcceptPerasSduRejectedBeforeDeliveryDuringProvisional() throws InterruptedException {
    // HIGH-2 (4): a proto-16 SDU before any responder proto-0 SDU is rejected in readSdu,
    // before channel delivery — nothing is buffered for the Peras channel.
    byte[] payload = new CborWriter().writeUInt(42).toByteArray();
    FrameBearer bearer = new FrameBearer(frame(16, payload, false));
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
    mux.provisionalPerasSupport(true);
    try {
      MuxChannel peras = mux.responderChannel(MiniProtocolId.PERAS_CERT);
      mux.start();
      assertThrows(
          MuxException.class,
          () -> peras.receive(r -> r.readUInt()),
          "pre-accept Peras SDU must not be delivered");
      assertTrue(mux.perasSduBeforeHandshakeAccept(), "pre-accept Peras SDU recorded");
      assertTrue(bearer.awaitClosed(5, TimeUnit.SECONDS), "teardown closes the bearer");
    } finally {
      mux.close();
    }
  }

  @Test
  @Timeout(10)
  void finalizeWithAgreedFalseAfterProvisionalSduReportsViolation() {
    // HIGH-2 (5), mux half: a provisionally admitted SDU with agreed=false violates on
    // finalize; the accepted flag stays false and the provisional window clears.
    byte[] handshake = new CborWriter().writeUInt(1).toByteArray();
    byte[] payload = new CborWriter().writeUInt(42).toByteArray();
    FrameBearer bearer =
        new FrameBearer(concat(frame(0, handshake, true), frame(16, payload, false)));
    Mux mux = new Mux(bearer, 0, Mux.N2N_PROTOCOLS);
    mux.provisionalPerasSupport(true);
    try {
      mux.start();
      awaitUntil("provisional Peras SDU recorded", mux::perasSduDuringProvisional);
      assertTrue(mux.finalizePerasSupport(false), "agreed=false after provisional SDU violates");
      assertFalse(mux.acceptedPerasSupport());
      assertFalse(mux.provisionalPerasSupport());
    } finally {
      mux.close();
    }
  }

  private static void awaitUntil(String what, BooleanSupplier condition) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for: " + what);
      }
      LockSupport.parkNanos(100_000);
    }
  }

  @Test
  @Timeout(20)
  void egressSchedulerAdmitsTiersInOrderHighPerasBlockFetchLow() throws InterruptedException {
    EgressScheduler sched = new EgressScheduler(EgressScheduling.PRIORITY);
    List<EgressPriority> admitted = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch releaseHolder = new CountDownLatch(1);
    Thread holder =
        new Thread(
            () -> {
              sched.begin(EgressPriority.LOW);
              try {
                releaseHolder.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } finally {
                sched.end();
              }
            });
    holder.start();
    awaitUntil("holder occupies the bearer", sched::busyForTest);

    List<Thread> waiters = new ArrayList<>();
    // Park in reverse priority order so admission order cannot be arrival order.
    for (EgressPriority priority :
        new EgressPriority[] {
          EgressPriority.LOW, EgressPriority.NORMAL, EgressPriority.ELEVATED, EgressPriority.HIGH
        }) {
      Thread t =
          new Thread(
              () -> {
                sched.begin(priority);
                admitted.add(priority);
                sched.end();
              });
      waiters.add(t);
      t.start();
    }
    awaitUntil(
        "all four tiers parked",
        () ->
            sched.waitingLowForTest() >= 1
                && sched.waitingNormalForTest() == 1
                && sched.waitingElevatedForTest() == 1
                && sched.waitingHighForTest() == 1);

    releaseHolder.countDown();
    holder.join(TimeUnit.SECONDS.toMillis(10));
    for (Thread t : waiters) {
      t.join(TimeUnit.SECONDS.toMillis(10));
    }
    assertEquals(
        List.of(
            EgressPriority.HIGH,
            EgressPriority.ELEVATED,
            EgressPriority.NORMAL,
            EgressPriority.LOW),
        new ArrayList<>(admitted),
        "admission order HIGH > Peras(ELEVATED) > BlockFetch(NORMAL) > LOW");
    sched.shutdown();
  }
}
