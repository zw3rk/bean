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
package com.zw3rk.bean.index.rollback;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.api.InboundN2nListener;
import com.zw3rk.bean.network.protocols.api.N2nResponderSession;
import java.io.IOException;
import java.util.function.Consumer;

/** TCP N2N peer that serves a controlled rollback and its matching block window. */
public final class ScriptedRollbackPeer implements AutoCloseable {

  private static final int EVENT_BUFFER_CAPACITY = 64;

  private final N2nResponderSession session;

  public ScriptedRollbackPeer(
      int port,
      long networkMagic,
      RollbackWindowChainReader reader,
      Point rollbackPoint,
      int forwardCount,
      long rollbackDelayMillis,
      Consumer<String> eventSink)
      throws IOException {
    ScriptedRollbackChainSyncServer chain =
        new ScriptedRollbackChainSyncServer(
            reader, rollbackPoint, forwardCount, rollbackDelayMillis, eventSink);
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
            port,
            networkMagic,
            1,
            false,
            false,
            false,
            false,
            EVENT_BUFFER_CAPACITY);
    session = InboundN2nListener.open(settings, chain);
  }

  public void start() {
    session.start();
  }

  public int port() {
    return session.port();
  }

  @Override
  public void close() {
    session.close();
  }
}
