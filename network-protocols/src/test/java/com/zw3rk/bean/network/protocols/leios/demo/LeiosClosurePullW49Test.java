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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The client half of an rc-2026w49 closure pull: bean requests an EB's transactions with the
 * sparse bitmap and pairs the tag-pin reply ({@code msgLeiosBlockTxs = [4, [* #6.24(bytes)]]},
 * leiosFetch.cddl at ouroboros-consensus {@code a65b396b}, consensus#2541) with its outstanding
 * request, as on W42.
 *
 * <p>Regression (w49devnet run 20261204-210633): {@link LeiosEbFollower#pullClosure} sent W49
 * replies to the W41 branch, which pairs bodies with the bitmaps the reply echoes. The tag pin
 * echoes none, so not one body was ever accepted: a cardano-node served 725 txs (200,100 bytes) per
 * request and bean logged {@code CLOSURE_INCOMPLETE} for every EB, folded certified RBs body-only
 * and diverged its ledger.
 */
final class LeiosClosurePullW49Test {

  private static final long REPLY_TIMEOUT_NANOS = 5_000_000_000L;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private static final List<byte[]> BODIES =
      List.of(
          new byte[] {(byte) 0x82, 0x01, 0x02},
          new byte[] {0x43, 0x0a, 0x0b, 0x0c},
          new byte[] {(byte) 0xa0});

  private static final DemoPoint POINT = new DemoPoint(100, filled(32, 0x7b));

  private static byte[] filled(int length, int value) {
    byte[] b = new byte[length];
    java.util.Arrays.fill(b, (byte) value);
    return b;
  }

  /** The EB that references {@link #BODIES} by their Blake2b-256 and size. */
  private static Block eb() {
    List<TxRef> refs = new ArrayList<>();
    for (byte[] body : BODIES) {
      refs.add(new TxRef(Blake2b.hash256(body), body.length));
    }
    return new Block(refs);
  }

  /** A W49 fetch server over a loopback mux whose bodies pass through {@code serve}. */
  private MuxChannel serve(UnaryOperator<byte[]> serve) throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Block eb = eb();
    DemoLeiosFetchServer.Store store =
        new DemoLeiosFetchServer.Store() {
          @Override
          public Optional<Block> block(DemoPoint p) {
            return p.equals(POINT) ? Optional.of(eb) : Optional.empty();
          }

          @Override
          public List<byte[]> txs(DemoPoint p, List<ChunkBitmap> bitmaps) {
            return DemoLeiosFetch.selectedIndices(bitmaps).stream()
                .map(BODIES::get)
                .map(serve)
                .toList();
          }
        };
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosFetchServer(
                        serverMux.responderChannel(MiniProtocolId.LEIOS_FETCH),
                        store,
                        "cardano-node",
                        ProtocolViolationLog.shared(),
                        WireGeneration.W49)
                    .serve(() -> true));
    return clientMux.channel(MiniProtocolId.LEIOS_FETCH);
  }

  @Test
  @Timeout(30)
  @DisplayName("(+) W49: the tag-pin reply completes the closure, bodies in reference order")
  void w49TagPinReplyCompletesTheClosure() throws Exception {
    MuxChannel fetch = serve(UnaryOperator.identity());
    LeiosRelayStore store = new LeiosRelayStore();

    int pulled =
        LeiosEbFollower.pullClosure(
            fetch,
            POINT,
            eb(),
            store,
            REPLY_TIMEOUT_NANOS,
            Long.MAX_VALUE, // no total budget (NO_PULL_BUDGET_NANOS)
            WireGeneration.W49);

    assertEquals(BODIES.size(), pulled, "every body hash-verified");
    assertTrue(store.hasTxs(POINT), "the closure is deposited");
    List<byte[]> held =
        store.txs(POINT, DemoLeiosFetch.selectIndices(new int[] {0, 1, 2}, WireGeneration.W49));
    for (int i = 0; i < BODIES.size(); i++) {
      assertArrayEquals(BODIES.get(i), held.get(i), "body " + i);
    }
  }

  @Test
  @Timeout(30)
  @DisplayName(
      "(-) W49: a body that does not hash to its reference rejects the reply"
          + " (JobCommitmentMismatch, BF-3)")
  void w49CorruptBodyIsRefused() throws Exception {
    MuxChannel fetch =
        serve(
            body -> {
              byte[] corrupt = body.clone();
              corrupt[corrupt.length - 1] ^= 0x01; // same size, wrong hash
              return corrupt;
            });
    LeiosRelayStore store = new LeiosRelayStore();

    // BF-3: upstream (e77b540d0 Replies.hs:1232-1241) fails the whole reply with
    // JobCommitmentMismatch and ends the connection; the pull now throws instead of returning 0.
    ClosureCommitment.Mismatch rejected =
        assertThrows(
            ClosureCommitment.Mismatch.class,
            () ->
                LeiosEbFollower.pullClosure(
                    fetch,
                    POINT,
                    eb(),
                    store,
                    REPLY_TIMEOUT_NANOS,
                    Long.MAX_VALUE, // no total budget (NO_PULL_BUDGET_NANOS)
                    WireGeneration.W49));

    assertEquals(0, rejected.refIndex(), "the first mismatching reference is named");
    assertFalse(store.hasTxs(POINT), "a corrupt closure is never deposited");
  }
}
