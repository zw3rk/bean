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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * #116, piece 2 — end-to-end over a loopback TCP socket pair: a {@link LeiosProducerService} forges
 * an EB from its mempool, mirrors it into its demo-wire store ({@link
 * LeiosProducerService#enableDemoWire}), and the demo-wire <b>responders</b> ({@link
 * DemoLeiosNotifyServer} mux 18 + {@link DemoLeiosFetchServer} mux 19) serve it to a demo peer. The
 * peer learns the EB offer over LeiosNotify and pulls the EB body (byte-exact: it re-hashes to the
 * offered point) + its transactions over LeiosFetch. Proves the producer→demo-wire diffusion path
 * the magic-164 supervisor uses ({@code --leios-wire demo}).
 */
final class LeiosDemoWireLoopbackTest {

  // σ_c = 1/1 ⇒ committee covers all pools; the EB forge itself is committee-independent.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private Mux clientMux;
  private Mux serverMux;
  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;
  private final AtomicBoolean running = new AtomicBoolean(true);

  @AfterEach
  void tearDown() {
    running.set(false);
    close(clientMux);
    close(serverMux);
    close(clientSocket);
    close(serverSocket);
    close(listener);
  }

  private static void close(AutoCloseable c) {
    if (c != null) {
      try {
        c.close();
      } catch (Exception ignored) {
        // best-effort
      }
    }
  }

  private void wire() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    serverSocket = listener.accept();
    clientSocket.setTcpNoDelay(true);
    serverSocket.setTcpNoDelay(true);
    clientMux =
        new Mux(new StreamBearer(clientSocket.getInputStream(), clientSocket.getOutputStream()));
    serverMux =
        new Mux(new StreamBearer(serverSocket.getInputStream(), serverSocket.getOutputStream()));
    clientMux.start();
    serverMux.start();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A minimal standalone Conway tx spending {@code inputId#0} (mirrors LeiosProducerNotifierTest).
   */
  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool mempoolWith(byte[]... inputIds) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputIds) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputIds) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in, 5000)));
    }
    return mempool;
  }

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  @Test
  @Timeout(30)
  void aDemoPeerPullsTheProducersForgedEbOverMux18And19() throws IOException {
    // The producer: built from a stake distribution, with a mempool holding two txs to pack into an
    // EB. The committee is irrelevant to EB forging (it gates voting), so any local pool id works.
    byte[] p0 = pool(0);
    Mempool mempool = mempoolWith(filled(32, 0x0A), filled(32, 0x0B));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
            .orElseThrow();

    // Turn on the demo wire, then forge: the forged EB is mirrored into the demo store.
    LeiosRelayStore demoStore = svc.enableDemoWire();
    long slot = 4242L;
    Optional<EndorserBlock> forged = svc.onForgeTick(slot);
    assertTrue(forged.isPresent(), "a non-empty mempool yields a forged EB");
    EndorserBlock eb = forged.get();
    // The demo wire addresses the EB by the prototype's fixed-width eb-body hash, not eb.id().
    byte[] demoEbHash = LeiosProducerService.toDemoBlock(eb).computeEbHash();

    // Subscribe a downstream peer (seeded with offers for everything the store holds) before
    // starting the servers, exactly as the relay path does.
    DemoLeiosNotifyServer.Source notifySource = demoStore.notificationSource();

    wire();
    MuxChannel fetchResponder = serverMux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    MuxChannel notifyResponder = serverMux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    Thread.ofVirtual()
        .start(() -> new DemoLeiosFetchServer(fetchResponder, demoStore).serve(running::get));
    Thread.ofVirtual()
        .start(() -> new DemoLeiosNotifyServer(notifyResponder, notifySource).serve(running::get));

    // ---- demo peer (client) side ----
    MuxChannel notify = clientMux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    notify.send(new DemoLeiosNotify.RequestNext().encode());
    DemoLeiosNotify.BlockOffer offer =
        assertInstanceOf(
            DemoLeiosNotify.BlockOffer.class, DemoLeiosNotify.decode(notify.receiveItem()));
    assertEquals(slot, offer.point().slot(), "offer is for the forged EB's slot");
    assertArrayEquals(demoEbHash, offer.point().ebHash(), "offer addresses the forged EB");

    MuxChannel fetch = clientMux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    fetch.send(new DemoLeiosFetch.BlockRequest(offer.point()).encode());
    DemoLeiosFetch.Block served =
        assertInstanceOf(DemoLeiosFetch.Block.class, DemoLeiosFetch.decode(fetch.receiveItem()));
    assertEquals(eb.referenceCount(), served.references().size(), "all tx refs served");
    // Byte-exact: the served EB hashes back to the point the producer offered it by.
    assertArrayEquals(offer.point().ebHash(), served.computeEbHash());

    // The referenced tx bodies are pullable too (mirrored from the producer's CIP store).
    fetch.send(
        new DemoLeiosFetch.BlockTxsRequest(
                offer.point(), DemoLeiosFetch.selectFirst(eb.referenceCount()))
            .encode());
    DemoLeiosFetch.BlockTxs txs =
        assertInstanceOf(DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(fetch.receiveItem()));
    assertEquals(eb.referenceCount(), txs.txs().size(), "the forged EB's tx bodies are served");

    fetch.send(new DemoLeiosFetch.Done().encode());
  }
}
