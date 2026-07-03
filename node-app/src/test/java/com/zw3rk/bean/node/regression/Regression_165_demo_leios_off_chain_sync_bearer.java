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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosEbFollower;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.NodeFollower;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (#165): with {@code --leios-wire demo}, {@code FullNodeMain} handed the OUTBOUND
 * single-peer {@code NodeFollower.follow} a live {@code demoLeiosStore}, so the follow opened the
 * magic-164 demo Leios EB wire — {@code DemoLeiosNotify} (mux 18) + {@code DemoLeiosFetch} (mux 19),
 * both the servers <b>and</b> the {@code consume-demo-leios-eb} initiator — on the <b>same</b> N2N
 * connection that runs continuous chain-sync + block-fetch.
 *
 * <p>The live magic-164 relay withholds/resets {@code LeiosNotify} on a chain-syncing bearer (see
 * {@link LeiosEbFollower#follow} "Why dedicated" + {@code lode/research/leios/testnet-wire.md}). The
 * mux termination log showed {@code p18.r r1/s0} / {@code p19.r r1/s0} then {@code Connection
 * reset}; the main chain follow froze (CPU→0, tip stuck). With {@code --leios-wire none} it followed
 * fine. The EB layer already has a <b>dedicated</b> home: the {@code leios-eb-fetch} thread ({@link
 * LeiosEbFollower#follow} on its own connection) fetches it, and the inbound {@code --listen} serve
 * ({@code relay.leiosRelay(store)}) serves it — so the chain-sync-bearer demo wire was redundant AND
 * harmful.
 *
 * <p>The fix flips {@link NodeFollower#followBearerOpensDemoLeios} to {@code false}: the outbound
 * chain-sync follow bearer never opens the demo EB wire, even when a live store is threaded through
 * for the dedicated + inbound paths.
 */
final class Regression_165_demo_leios_off_chain_sync_bearer {

  private final AtomicBoolean running = new AtomicBoolean(true);
  private Mux clientMux;
  private Mux serverMux;
  private ServerSocket listener;
  private Socket clientSocket;
  private Socket serverSocket;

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

  /**
   * THE #165 FIX: the outbound chain-sync/diffusion follow bearer must NOT open the demo Leios EB
   * wire, even when a live {@code demoLeiosStore} is present (it is threaded through for the
   * dedicated {@code leios-eb-fetch} follow + the inbound serve). Before the fix this returned
   * {@code true} for a present store, so the follow opened mux 18/19 on the chain-syncing bearer and
   * the relay reset it — this assertion is the RED that the fix turns GREEN.
   */
  @Test
  void outboundFollowBearerNeverOpensTheDemoLeiosWire() {
    assertFalse(
        NodeFollower.followBearerOpensDemoLeios(new LeiosRelayStore()),
        "#165: a chain-syncing follow bearer must not open the demo Leios EB wire (mux 18/19) even"
            + " when a live demo store is present — the relay resets it, wedging the follow");
    assertFalse(
        NodeFollower.followBearerOpensDemoLeios(null),
        "no demo store ⇒ certainly no demo wire on this bearer");
  }

  /**
   * Documents the class: the demo EB wire the outbound follow must not open is exactly mux 18/19,
   * inside the Leios EB id range [16,19]. The chain-sync bearer opens none of these; they ride the
   * dedicated connection (below) + the inbound serve.
   */
  @Test
  void theDemoEbWireIsMux18And19() {
    assertEquals(18, DemoLeiosNotify.MINI_PROTOCOL_ID, "DemoLeiosNotify is mux 18");
    assertEquals(19, DemoLeiosFetch.MINI_PROTOCOL_ID, "DemoLeiosFetch is mux 19");
    assertTrue(
        DemoLeiosNotify.MINI_PROTOCOL_ID >= 16 && DemoLeiosFetch.MINI_PROTOCOL_ID <= 19,
        "the demo EB wire lives in the Leios EB id range 16..19");
  }

  /**
   * Positive (EB1/EB3 unaffected): the <b>dedicated</b> EB fetch path still opens + drives the demo
   * wire end-to-end. {@link LeiosEbFollower#followInto} — the drainer the {@code leios-eb-fetch}
   * thread runs on its own connection — opens mux 18/19 against bean's own demo responders and folds
   * the offered EB into its store. Removing the wire from the chain-sync bearer must not touch this.
   */
  @Test
  @Timeout(30)
  void dedicatedEbFetchPathStillOpensAndServesTheDemoWire() throws IOException {
    // The EB the relay holds, addressed by its real hash; seeded so a subscriber gets a BlockOffer.
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(new DemoLeiosFetch.TxRef(hash(1), 3), new DemoLeiosFetch.TxRef(hash(2), 2)));
    DemoPoint point = new DemoPoint(4242, eb.computeEbHash());
    LeiosRelayStore serverStore = new LeiosRelayStore();
    serverStore.putEb(point, eb);

    wire();
    // Server (relay) side: bean's demo responders on mux 18 (notify) + 19 (fetch).
    DemoLeiosNotifyServer.Source notifySource = serverStore.notificationSource();
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosFetchServer(
                        serverMux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID), serverStore)
                    .serve(running::get));
    Thread.ofVirtual()
        .start(
            () ->
                new DemoLeiosNotifyServer(
                        serverMux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID), notifySource)
                    .serve(running::get));

    // Client (dedicated EB follower) side: drain ONE notification, opening mux 18/19 as initiator.
    MuxChannel notify = clientMux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
    MuxChannel fetch = clientMux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
    LeiosRelayStore clientStore = new LeiosRelayStore();
    LeiosEbFollower.Stats stats = LeiosEbFollower.followInto(notify, fetch, clientStore, 1);

    assertEquals(
        1,
        stats.ebsStored(),
        "the dedicated EB fetch path opened mux 18/19 and folded the offered EB into its store");
  }

  // ---- loopback plumbing (mirrors LeiosFollowLoopbackTest) ----

  private static byte[] hash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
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
}
