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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.node.DiffusionObserver;
import com.zw3rk.bean.node.DiffusionPath;
import java.util.function.BooleanSupplier;

/**
 * The <b>producer side</b> of topology (i) (M58, W1d): the NAT'd bean producer DIALS its relay's
 * {@code --upstream-listen} port (NAT-clean outbound), proves it is genuinely this pool's producer
 * (signs the relay's {@link RelayAuth} challenge with its relay-auth key, presenting the
 * cold-signed {@link RelayAuthCert}), then SERVES its chain back ({@link N2nDuplex}) — the
 * serve-on-outbound inversion (ADR-0017): the dialer serves, the relay (accepter) follows.
 * Reconnects with backoff on a drop.
 *
 * <p>This is the mirror of {@link RelayUpstreamListener}: it runs in the full node (it needs the
 * chain to serve + the mempool to diffuse), wired by the node's startup; the relay binary never
 * references it (so the relay stays ledger-free). The relay-auth key + cert are minted offline by
 * {@link RelayAuthKeygen} (the pool cold key signs once, then stays offline).
 */
public final class RelayUpstreamClient {

  private RelayUpstreamClient() {}

  private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
  // Steady-state read backstop: the producer parks serving at the tip, so a silently-dead relay
  // (no FIN/RST) must still trip a reconnect. Generously above the relay's KeepAlive cadence (20
  // s).
  private static final int READ_TIMEOUT_MILLIS = 135_000;
  private static final long DROP_POLL_MILLIS = 1_000;

  /**
   * Back-compat overload with no diffusion tracking (the egress serves through the bare reader, as
   * before A2). Prefer {@link #serve(String, int, long, byte[], RelayAuthCert, ChainReader,
   * Mempool, BooleanSupplier, long, DiffusionObserver)} so a relay pulling our forged block is
   * recorded.
   */
  public static void serve(
      String relayHost,
      int relayPort,
      long networkMagic,
      byte[] authSecret,
      RelayAuthCert cert,
      ChainReader chainToServe,
      Mempool mempool,
      BooleanSupplier running,
      long reconnectBackoffMillis) {
    serve(
        relayHost,
        relayPort,
        networkMagic,
        authSecret,
        cert,
        chainToServe,
        mempool,
        running,
        reconnectBackoffMillis,
        DiffusionObserver.NOOP);
  }

  /**
   * Connect to {@code relayHost:relayPort}, authenticate, serve {@code chainToServe} (and diffuse
   * {@code mempool}, nullable), and reconnect on drop until {@code running} goes false. Blocking —
   * run on a virtual thread (one per relay).
   *
   * <p>A2: {@code diffusion} (default {@link DiffusionObserver#NOOP}) closes the measured #88 blind
   * spot — the served reader is wrapped in a {@link DiffusionPath#RELAY_EGRESS}-tagged {@link
   * LoggingChainReader}, so a relay rolling our forged header (announce) and pulling our block
   * (BlockFetch) populates the trailing {@code relay_announce_ms}/{@code relay_n_pulls} columns of
   * {@code forge-diffusion-<net>.csv}. Without this a relay-only forge logged {@code
   * announce=blank,n_pulls=0} while the block LANDED. The wrap is a transparent decorator (the
   * relay follows identically); it is built once and reused across reconnects.
   */
  public static void serve(
      String relayHost,
      int relayPort,
      long networkMagic,
      byte[] authSecret,
      RelayAuthCert cert,
      ChainReader chainToServe,
      Mempool mempool,
      BooleanSupplier running,
      long reconnectBackoffMillis,
      DiffusionObserver diffusion) {
    // A2: wrap the served reader so the relay egress feeds RELAY_EGRESS announce/pull timings. NOOP
    // diffusion ⇒ the wrap is inert (no recording) but still transparent, so the legacy overload is
    // byte-for-byte unchanged behaviour.
    ChainReader served = egressReader(chainToServe, relayHost, relayPort, diffusion);
    while (running.getAsBoolean()) {
      Mux mux = null;
      try {
        mux =
            Mux.connectTcp(
                relayHost,
                relayPort,
                CONNECT_TIMEOUT_MILLIS,
                READ_TIMEOUT_MILLIS,
                RelayUpstreamListener.UPSTREAM_PROTOCOLS);
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), networkMagic);
        if (handshake instanceof HandshakeResult.Accepted) {
          // Prove we are the genuine producer for this pool: sign the relay's fresh challenge.
          RelayAuth.respond(
              mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
              authSecret,
              cert,
              networkMagic);
          // Serve our chain (forged blocks diffuse) + our mempool so the relay follows and fans
          // out.
          N2nDuplex.start(mux, served, mempool);
          System.out.printf(
              "🔗 producer: connected to relay %s:%d — serving our chain%n", relayHost, relayPort);
          // Park until the connection drops (the relay drives the follow + KeepAlive), then
          // reconnect.
          while (running.getAsBoolean() && !mux.isClosed()) {
            Thread.sleep(DROP_POLL_MILLIS);
          }
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        closeQuietly(mux);
        return;
      } catch (RuntimeException dropped) {
        // connect failed or the connection dropped — fall through to the backoff + reconnect
      } finally {
        closeQuietly(mux);
      }
      if (!sleep(running, reconnectBackoffMillis)) {
        return; // interrupted during backoff
      }
    }
  }

  /**
   * A2: the relay-egress reader wrap — the producer→relay serve path decorated so every announce
   * (ChainSync RollForward) and pull (BlockFetch) is tagged {@link DiffusionPath#RELAY_EGRESS} and
   * fed to {@code diffusion}. Extracted (and public) so the wiring is unit-testable without a live
   * TCP round trip. The peer label ({@code relay-egress:<host>:<port>}) only names the link in the
   * decorator's own throttled log; the tracker keys diffusion by block hash, not by peer. A {@link
   * DiffusionObserver#NOOP} observer yields a transparent, non-recording decorator.
   */
  public static ChainReader egressReader(
      ChainReader chainToServe, String relayHost, int relayPort, DiffusionObserver diffusion) {
    return new LoggingChainReader(
        chainToServe,
        "relay-egress:" + relayHost + ":" + relayPort,
        diffusion,
        DiffusionPath.RELAY_EGRESS);
  }

  private static void closeQuietly(Mux mux) {
    if (mux != null) {
      mux.close();
    }
  }

  /** Sleep {@code millis} unless interrupted; returns false if interrupted (stop the loop). */
  private static boolean sleep(BooleanSupplier running, long millis) {
    if (!running.getAsBoolean()) {
      return false;
    }
    try {
      Thread.sleep(millis);
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
