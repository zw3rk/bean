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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.ClosureFetchOutcome;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BF-3 / LEIOS-W51 Q5, end to end on one voter: a peer serves the EB's closure with the first tx
 * byte flipped. Upstream rejects the reply ({@code JobCommitmentMismatch}) and its voter acts only
 * on {@code AcquiredEbTxs} (ouroboros-consensus {@code e77b540d0}, {@code Leios/Voting.hs:230}), so
 * no vote is cast for an EB whose closure was never acquired. Bean must do the same: the tampered
 * fetch is named and counted, the closure is never held, and the producer casts no vote; the same
 * EB served untampered is held and voted.
 */
final class Regression_bf3_tampered_closure_is_never_voted {

  private static final long MAGIC = 42;

  // lHdr=2 ⇒ the vote window opens at announce+6; lVote=20 ⇒ it closes at announce+26.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final long ANNOUNCE = 100;
  private static final long NOW = ANNOUNCE + 6;

  private static final List<byte[]> BODIES =
      List.of(new byte[] {(byte) 0x82, 0x01, 0x02}, new byte[] {0x43, 0x0a, 0x0b, 0x0c});

  private static final DemoLeiosFetch.Block EB = ebOver(BODIES);
  private static final DemoPoint POINT = new DemoPoint(ANNOUNCE, EB.computeEbHash());

  private static DemoLeiosFetch.Block ebOver(List<byte[]> txs) {
    return new DemoLeiosFetch.Block(
        txs.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  private static byte[] bytes(int n, int fill) {
    byte[] b = new byte[n];
    java.util.Arrays.fill(b, (byte) fill);
    return b;
  }

  /** A W49 LeiosFetch upstream on a loopback port, optionally flipping each reply's first byte. */
  private static final class Upstream implements AutoCloseable {
    private final ServerSocket listener;
    private final boolean tamper;
    private volatile boolean running = true;

    Upstream(boolean tamper) throws IOException {
      this.tamper = tamper;
      this.listener = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
      Thread.ofVirtual()
          .start(
              () -> {
                while (running) {
                  try {
                    Socket s = listener.accept();
                    Thread.ofVirtual().start(() -> serveOne(s));
                  } catch (IOException closed) {
                    return;
                  }
                }
              });
    }

    private void serveOne(Socket s) {
      try {
        Mux mux = new Mux(new StreamBearer(s.getInputStream(), s.getOutputStream()));
        mux.start();
        HandshakeServer.respond(mux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC);
        DemoLeiosFetchServer.Store store =
            new DemoLeiosFetchServer.Store() {
              @Override
              public Optional<DemoLeiosFetch.Block> block(DemoPoint p) {
                return p.equals(POINT) ? Optional.of(EB) : Optional.empty();
              }

              @Override
              public List<byte[]> txs(DemoPoint p, List<DemoLeiosFetch.ChunkBitmap> bitmaps) {
                List<byte[]> served = new ArrayList<>();
                for (int idx : DemoLeiosFetch.selectedIndices(bitmaps)) {
                  served.add(BODIES.get(idx).clone());
                }
                if (tamper && !served.isEmpty()) {
                  served.getFirst()[0] ^= 0x01;
                }
                return served;
              }
            };
        new DemoLeiosFetchServer(
                mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                store,
                "referee",
                ProtocolViolationLog.shared(),
                WireGeneration.W49)
            .serve(() -> running);
      } catch (RuntimeException | IOException ended) {
        // connection over
      }
    }

    @Override
    public void close() throws IOException {
      running = false;
      listener.close();
    }
  }

  private static LeiosProducerService votingService(byte[] pool) {
    List<byte[]> locals = List.of(pool);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(locals),
            locals,
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow(() -> new IllegalStateException("producer must build from a 1-pool stake"));
  }

  /** Announce the EB, fetch its closure from {@code upstream} into the voter's store, vote. */
  private static ClosureFetchOutcome fetchThenVote(
      LeiosProducerService svc, byte[] rbHash, Upstream upstream) {
    LeiosRelayStore store = svc.enableDemoWire();
    svc.onRbAnnouncement(rbHash, ANNOUNCE, POINT.ebHash());
    svc.setSelectedTipSupplier(() -> Optional.of(rbHash.clone()));
    ClosureFetchOutcome outcome =
        LeiosEbFollower.fetchClosureOutcome(
            "127.0.0.1",
            upstream.listener.getLocalPort(),
            MAGIC,
            POINT,
            store,
            5_000_000_000L,
            WireGeneration.W49,
            slot -> 400_000L);
    svc.onVoteTick(NOW);
    return outcome;
  }

  @Test
  @Timeout(60)
  void aTamperedClosureIsRejectedCountedAndNeverVoted() throws Exception {
    LeiosProducerService svc = votingService(bytes(28, 0x41));
    long before = LeiosEbFollower.closureCommitmentMismatches();
    try (Upstream tampered = new Upstream(true)) {
      ClosureFetchOutcome outcome = fetchThenVote(svc, bytes(32, 0x42), tampered);

      assertEquals(ClosureFetchOutcome.COMMITMENT_MISMATCH, outcome);
    }
    assertEquals(before + 1, LeiosEbFollower.closureCommitmentMismatches(), "counted");
    assertFalse(svc.enableDemoWire().hasTxs(POINT), "the tampered closure is never held");
    assertTrue(
        svc.status().contains("votes cast=0"), "no vote for a rejected closure: " + svc.status());
  }

  @Test
  @Timeout(60)
  void anUntamperedClosureIsAcceptedAndVoted() throws Exception {
    LeiosProducerService svc = votingService(bytes(28, 0x51));
    long before = LeiosEbFollower.closureCommitmentMismatches();
    try (Upstream honest = new Upstream(false)) {
      ClosureFetchOutcome outcome = fetchThenVote(svc, bytes(32, 0x52), honest);

      assertEquals(ClosureFetchOutcome.SERVED, outcome);
    }
    assertEquals(before, LeiosEbFollower.closureCommitmentMismatches());
    assertTrue(svc.enableDemoWire().hasTxs(POINT));
    assertTrue(svc.status().contains("votes cast=1"), "the held closure is voted: " + svc.status());
  }
}
