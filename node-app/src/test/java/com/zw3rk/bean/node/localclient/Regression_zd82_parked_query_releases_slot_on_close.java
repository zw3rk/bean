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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD82 (review): a query parked until the ledger is bound must not outlive its client. The park
 * waits in short slices and gives up once the connection is closed, so the server thread ends and
 * the N2C connection slot is released instead of being held until the bind (or 30 min), which let
 * retrying clients exhaust the 64-slot cap during a long boot.
 */
final class Regression_zd82_parked_query_releases_slot_on_close {

  private static final int HANDSHAKE = 0;
  private static final int LOCAL_STATE_QUERY = 7;
  private static final byte[] DELEGATIONS =
      HexFormat.of().parseHex("820082008207" + "820a80"); // GetFilteredDelegations [10, []]

  /** (-) Dispatcher level: a closed connection ends the park; fails without the slice poll. */
  @Test
  @Timeout(30)
  void theParkEndsWhenTheConnectionIsClosed() {
    LedgerBindLatch latch = new LedgerBindLatch();
    latch.expect();
    NodeQueryState state =
        new NodeQueryState() {
          @Override
          public LedgerBindLatch ledgerBind() {
            return latch;
          }
        };
    LocalStateQueryDispatcher d =
        new LocalStateQueryDispatcher(
            2, state, () -> Era.DIJKSTRA, null, null, () -> LeiosPrototype.W42);
    AtomicBoolean open = new AtomicBoolean(true);
    BooleanSupplier probe = open::get;
    new Thread(
            () -> {
              try {
                Thread.sleep(300);
              } catch (InterruptedException ignored) {
                // test teardown
              }
              open.set(false);
            })
        .start();
    assertThrows(IllegalStateException.class, () -> d.answer(DELEGATIONS, probe));
    assertTrue(latch.isPending(), "it gave up; the bind is still outstanding");
  }

  /** (-) Server level: a client that closes while parked frees its connection slot promptly. */
  @Test
  @Timeout(60)
  void aClosedClientFreesItsSlotWhileTheQueryIsParked() throws Exception {
    Path socket = Path.of("/tmp", "cb-n2c-zd82-" + System.nanoTime() + ".sock");
    CountDownLatch parked = new CountDownLatch(1);
    CountDownLatch released = new CountDownLatch(1);
    LocalStateQueryHandler handler =
        new LocalStateQueryHandler() {
          @Override
          public byte[] answer(byte[] queryCbor) {
            return answer(queryCbor, () -> true);
          }

          @Override
          public byte[] answer(byte[] queryCbor, BooleanSupplier open) {
            parked.countDown();
            while (open.getAsBoolean()) {
              try {
                Thread.sleep(50); // stands in for the dispatcher's park slices
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
              }
            }
            released.countDown();
            throw new IllegalStateException("connection closed while parked");
          }
        };
    try (NodeToClientServer server =
        new NodeToClientServer(socket, 42, Mempool.witnessesValid(1 << 20), handler)) {
      server.start();
      int free = server.freeConnectionSlots();
      try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
        channel.connect(UnixDomainSocketAddress.of(socket));
        Mux mux =
            new Mux(
                new StreamBearer(
                    Channels.newInputStream(channel), Channels.newOutputStream(channel)));
        mux.start();
        assertTrue(NodeToClientHandshake.negotiate(mux.channel(HANDSHAKE), 42).accepted());
        mux.channel(LOCAL_STATE_QUERY).send(LocalStateQuery.acquireVolatileTip());
        mux.channel(LOCAL_STATE_QUERY).send(LocalStateQuery.query(DELEGATIONS));
        assertTrue(parked.await(10, TimeUnit.SECONDS), "the query reached the handler");
        assertEquals(free - 1, server.freeConnectionSlots(), "the live connection holds a slot");
        mux.close(); // the client goes away while its query is parked
      }
      assertTrue(released.await(10, TimeUnit.SECONDS), "the parked query was released");
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (server.freeConnectionSlots() != free && System.nanoTime() < deadline) {
        Thread.sleep(25);
      }
      assertEquals(free, server.freeConnectionSlots(), "the connection slot is released");
    } finally {
      java.nio.file.Files.deleteIfExists(socket);
    }
  }
}
