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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.Block;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.ChunkBitmap;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch.TxRef;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * BF-3 / LEIOS-W51 Q5: a peer serves an EB's closure with the first byte of the first transaction
 * of every {@code MsgLeiosBlockTxs} flipped — codec-valid, same size, wrong hash.
 *
 * <p>Upstream (ouroboros-consensus {@code e77b540d0}, {@code LeiosFetch/Client/Replies.hs}) fails
 * that reply whole with {@code ExnLeiosBlockTxsJobMismatch … JobCommitmentMismatch} ({@code
 * :1232-1241}), writes none of it, releases the jobs for another peer ({@code :1003-1007}) and
 * disconnects the peer ({@code RethrowPolicy.hs:135}). Before the fix bean kept the reply's correct
 * bodies, silently left the tampered one missing, re-requested it from the same peer and ended
 * {@code CLOSURE_INCOMPLETE}: nothing applied, but nothing named or counted either.
 */
final class Regression_bf3_closure_commitment_mismatch {

  private static final long REPLY_TIMEOUT_NANOS = 5_000_000_000L;

  private static final List<byte[]> BODIES =
      List.of(
          new byte[] {(byte) 0x82, 0x01, 0x02},
          new byte[] {0x43, 0x0a, 0x0b, 0x0c},
          new byte[] {(byte) 0xa0});

  private static final Block EB = eb();

  private static final DemoPoint POINT = new DemoPoint(27, EB.computeEbHash());

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  private static Block eb() {
    List<TxRef> refs = new ArrayList<>();
    for (byte[] body : BODIES) {
      refs.add(new TxRef(Blake2b.hash256(body), body.length));
    }
    return new Block(refs);
  }

  /** A fetch server over a loopback mux; {@code tamper} flips byte 0 of each reply's first tx. */
  private MuxChannel serve(WireGeneration wire, boolean tamper, AtomicInteger txsRequests)
      throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(clientMux);
    muxes.add(serverMux);
    clientMux.start();
    serverMux.start();
    DemoLeiosFetchServer.Store store =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<Block> block(DemoPoint p) {
            return p.equals(POINT) ? Optional.of(EB) : Optional.empty();
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<ChunkBitmap> bitmaps) {
            txsRequests.incrementAndGet();
            List<byte[]> served = new ArrayList<>();
            for (int idx : DemoLeiosFetch.selectedIndices(bitmaps)) {
              served.add(BODIES.get(idx).clone());
            }
            if (tamper && !served.isEmpty()) {
              served.getFirst()[0] ^= 0x01; // the Q5 referee's closureTamper
            }
            return served;
          }
        };
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosFetchServer(
                        serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH),
                        store,
                        "referee",
                        ProtocolViolationLog.shared(),
                        wire)
                    .serve(() -> true));
    return clientMux.channel(MiniProtocolId.LEIOS_FETCH);
  }

  private static ClosureFetchOutcome fetch(
      MuxChannel channel, LeiosRelayStore store, WireGeneration wire) {
    try {
      return LeiosEbFollower.fetchClosureOnChannel(
          channel, "referee", POINT, store, REPLY_TIMEOUT_NANOS, wire, slot -> 400_000L, null);
    } catch (ClosureCommitment.Mismatch mismatch) {
      return ClosureFetchOutcome.COMMITMENT_MISMATCH; // how every caller maps it
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = WireGeneration.class,
      names = {"W36", "W41", "W42", "W49"})
  void aTamperedClosureIsRejectedWholeCountedAndNeverHeld(WireGeneration wire) throws Exception {
    AtomicInteger requests = new AtomicInteger();
    MuxChannel tampered = serve(wire, true, requests);
    LeiosRelayStore store = new LeiosRelayStore();
    long before = LeiosEbFollower.closureCommitmentMismatches();

    ClosureCommitment.Mismatch mismatch =
        assertThrows(
            ClosureCommitment.Mismatch.class,
            () ->
                LeiosEbFollower.fetchClosureOnChannel(
                    tampered,
                    "referee",
                    POINT,
                    store,
                    REPLY_TIMEOUT_NANOS,
                    wire,
                    slot -> 400_000L,
                    null),
            "a tampered closure reply is a named rejection, not CLOSURE_INCOMPLETE");

    assertEquals(0, mismatch.refIndex(), "the first mismatching reference is named");
    String ebHex = HexFormat.of().formatHex(POINT.ebHash());
    assertTrue(mismatch.getMessage().contains(ebHex), mismatch.getMessage());
    assertTrue(mismatch.getMessage().contains("announce slot 27"), mismatch.getMessage());
    assertTrue(mismatch.getMessage().contains("from "), mismatch.getMessage());
    assertTrue(
        mismatch.getMessage().contains(HexFormat.of().formatHex(EB.references().get(0).txHash())),
        mismatch.getMessage());
    assertEquals(before + 1, LeiosEbFollower.closureCommitmentMismatches(), "counted once");
    assertEquals(1, requests.get(), "the reply ends the pull: no re-request from that peer");
    assertFalse(store.hasTxs(POINT), "never partially applied: no closure deposited");
    assertTrue(store.txsFor(POINT.slot(), POINT.ebHash()).isEmpty(), "never votable");

    // Upstream releases the jobs, it does not abandon the EB: a correct copy from another peer
    // still completes it.
    MuxChannel honest = serve(wire, false, new AtomicInteger());
    assertEquals(ClosureFetchOutcome.SERVED, fetch(honest, store, wire));
    assertTrue(store.hasTxs(POINT), "the honest peer's closure is held");
    assertEquals(before + 1, LeiosEbFollower.closureCommitmentMismatches());
  }

  @ParameterizedTest
  @EnumSource(
      value = WireGeneration.class,
      names = {"W36", "W41", "W42", "W49"})
  void anUntamperedClosureIsServedAndNotCounted(WireGeneration wire) throws Exception {
    LeiosRelayStore store = new LeiosRelayStore();
    long before = LeiosEbFollower.closureCommitmentMismatches();

    assertEquals(
        ClosureFetchOutcome.SERVED, fetch(serve(wire, false, new AtomicInteger()), store, wire));

    assertTrue(store.hasTxs(POINT));
    assertEquals(before, LeiosEbFollower.closureCommitmentMismatches());
  }
}
