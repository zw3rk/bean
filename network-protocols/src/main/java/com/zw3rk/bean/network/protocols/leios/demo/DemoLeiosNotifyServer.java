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

import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import java.util.function.BooleanSupplier;

/**
 * The <b>responder</b> (relay/server) side of the testnet <b>LeiosNotify</b> mini-protocol (mux id
 * <b>18</b>). On each {@code MsgLeiosNotificationRequestNext} from a downstream peer it yields the
 * next notification — a {@link DemoLeiosNotify.BlockAnnouncement}, {@link
 * DemoLeiosNotify.BlockOffer}, {@link DemoLeiosNotify.BlockTxsOffer} or {@link
 * DemoLeiosNotify.Votes} — from a {@link Source}, exactly mirroring IOG's {@code
 * leiosNotifyServerPeer} (await RequestNext, run the handler, yield, repeat). This is the push side
 * that lets bean diffuse the Leios layer to peers (a Leios relay).
 *
 * <p>{@link Source#next} <b>blocks</b> until there is something to announce, like IOG's blocking
 * handler. Mocked/throwaway demo wire; see {@code lode/research/leios/testnet-wire.md}.
 */
public final class DemoLeiosNotifyServer {

  /** Supplies the next notification to push; blocks until one is available. */
  @FunctionalInterface
  public interface Source {
    /** The next server→client notification (never {@code RequestNext}/{@code Done}). */
    DemoLeiosNotify next() throws InterruptedException;
  }

  private final MuxChannel channel;
  private final Source source;

  public DemoLeiosNotifyServer(MuxChannel channel, Source source) {
    this.channel = channel;
    this.source = source;
  }

  /**
   * Serve notifications until the peer sends {@code Done} or {@code running} goes false / link
   * drops.
   */
  public void serve(BooleanSupplier running) {
    try {
      while (running.getAsBoolean()) {
        switch (DemoLeiosNotify.decode(channel.receiveItem())) {
          case DemoLeiosNotify.RequestNext ignored -> channel.send(source.next().encode());
          case DemoLeiosNotify.Done ignored -> {
            return;
          }
          default ->
              throw new IllegalStateException("LeiosNotify server received a server-only message");
        }
      }
    } catch (MuxException closed) {
      // peer disconnected — nothing to serve
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      // Release the subscription (if any) so a disconnected peer's queue leaves the broadcast set.
      if (source instanceof AutoCloseable closeable) {
        try {
          closeable.close();
        } catch (Exception ignored) {
          // best-effort cleanup
        }
      }
    }
  }
}
