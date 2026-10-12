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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for task #26 (see {@code lode/plan/relay-leios-notify-fetch-serving.md} §4): serving
 * LeiosNotify (mux 18) from an <b>empty</b> {@link LeiosRelayStore} means the responder blocks in
 * {@code Source.next()} — a {@code queue.take()} <b>off</b> the mux channel entirely ({@code
 * LeiosRelayStore.Subscription.next}). {@code mux.close()} (fired by the ingress loop the instant
 * the peer disconnects) closes every {@code MuxChannel}, which unblocks any responder parked in
 * {@code receiveItem()} — but it does <b>not</b> touch that queue. Pre-fix, {@code
 * RelayServer.serve()}'s teardown join sequence ends with a bare {@code leiosNotify.join()}, which
 * never returns; {@code serve()} never reaches its {@code finally}, and the connection slot (and
 * per-IP slot) leaks forever. Since an empty-store relay's notify responder blocks on <b>every</b>
 * peer that ever asks for notifications, this would exhaust {@code MAX_CONNECTIONS} under ordinary
 * Leios-testnet churn.
 *
 * <p>The fix interrupts the notify thread before joining it on teardown ({@code
 * RelayServer.serve()}); {@link
 * com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer#serve} already catches
 * {@code InterruptedException} and closes its subscription in a {@code finally}, so the interrupt
 * is a clean exit.
 *
 * <p><b>Red before the fix:</b> the peer disconnects mid-await and {@link
 * RelayServer#activeConnections()} never returns to 0 within the bound below — {@code serve()}'s
 * per-connection virtual thread is permanently parked at {@code leiosNotify.join()}. <b>Green
 * after:</b> the slot is released promptly.
 */
final class Regression_26_relay_leios_notify_disconnect_releases_slot {

  private static final long MAGIC = 164; // Leios testnet magic

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static void await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError(
            "condition not met within "
                + timeoutMillis
                + " ms — the notify responder's connection slot leaked (task #26)");
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(20)
  void aPeerThatDisconnectsMidAwaitOnAnEmptyStoreFreesItsSlot() throws Exception {
    // Change 1's exact production shape: an EMPTY store (the light relay follows no EB layer).
    try (RelayServer relay =
        LoopbackBind.relay(MAGIC, emptyReader()).leiosRelay(new LeiosRelayStore())) {
      relay.start();
      assertEquals(0, relay.activeConnections(), "no peer yet");

      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();

        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);
        await(() -> relay.activeConnections() == 1, 5_000);

        // Park the notify responder in Source.next() = queue.take(), OFF the mux channel: request
        // next, then wait past the point where the responder could possibly still be anywhere else
        // (receiveItem() → decode → source.next() is pure CPU with zero I/O in between, so a
        // bounded wait for a reply that will NEVER come — the store is empty — is also proof the
        // thread has long since entered queue.take()).
        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        long timeoutNanos = Duration.ofMillis(400).toNanos();
        assertThrows(
            MuxException.class,
            () -> notify.receiveItem(timeoutNanos),
            "an empty store never replies — the responder is parked in queue.take()");

        // Disconnect mid-await (no MsgDone — a real peer drop, e.g. a link failure or demotion).
        socket.close();
      }

      // The slot MUST be released: RED pre-fix (serve()'s teardown hangs at a bare
      // leiosNotify.join(), so activeConnections() never returns to 0 within this bound); GREEN
      // post-fix (the interrupt lets DemoLeiosNotifyServer.serve() exit cleanly).
      await(() -> relay.activeConnections() == 0, 10_000);
    }
  }
}
