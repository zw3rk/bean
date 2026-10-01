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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Owner decision 2026-10-01 (WS70): on a magic mismatch at the greatest common version, upstream
 * replies {@code Refused} (wire code 2), never {@code VersionMismatch} (code 0) — see {@link
 * com.zw3rk.bean.network.protocols.handshake.Regression_hs_magic_n2n_refused_wire_code}'s
 * javadoc for the primary-source citation. This covers the one case that test does not: a GENUINE
 * multi-network {@link RelayServer} ({@code addNetwork} called) whose HS-MAGIC-FALLBACK scan (WS66)
 * ALSO finds no owned magic at any version — e.g. a peer offering one uniform foreign magic across
 * its whole proposed range, same as {@link
 * RelayServerMagicDispatchTest#foreignMagicIsRefusedIdenticallyToToday}. From the wire's
 * perspective this is still "the greatest common version's magic did not match", so it must get the
 * same {@code Refused} treatment as the strict (single-network) path, not the {@code
 * VersionMismatch} bean sent before this fix.
 */
final class Regression_hs_magic_n2n_refused_fallback_exhausted {

  private static ChainReader tipReader(long blockNo) {
    Tip tip = new Tip(Point.ORIGIN, blockNo);
    return new ChainReader() {
      @Override
      public Tip tip() {
        return tip;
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

  private static NetworkBinding binding(long magic, ChainReader reader) {
    return new NetworkBinding(
        magic,
        reader,
        null,
        (base, peer) -> base,
        peer -> {},
        peer -> {},
        ProtocolViolationLog.NOOP,
        new TxIngestActivity(System::nanoTime),
        null,
        null,
        Integer.MAX_VALUE);
  }

  @Test
  @Timeout(15)
  void multiNetworkListenerRefusalWireCodeIsRefusedWhenFallbackFindsNoOwnedMagic()
      throws Exception {
    long primaryMagic = 2L;
    long secondaryMagic = 164L;
    long trulyForeignMagic = 999L; // owned by neither the primary nor the bound secondary
    try (RelayServer relay = new RelayServer(0, primaryMagic, tipReader(111))) {
      relay.addNetwork(binding(secondaryMagic, tipReader(222)));
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        // HandshakeClient.negotiate offers ONE uniform magic across its whole version range, so
        // the relay's magic-fallback scan (allowMagicFallback=true here: bindings.size()==2)
        // checks every version against trulyForeignMagic and finds no owned magic anywhere —
        // the fallback is exhausted, not merely skipped.
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), trulyForeignMagic);
        HandshakeResult.Refused refused = assertInstanceOf(HandshakeResult.Refused.class, hs);
        assertTrue(
            refused.reason().contains("Refused(v"),
            "upstream's Refused, keyed to the greatest common version: " + refused.reason());
        assertFalse(
            refused.reason().contains("VersionMismatch"),
            "VersionMismatch is only for when no version number overlaps at all: "
                + refused.reason());
      }
    }
  }
}
