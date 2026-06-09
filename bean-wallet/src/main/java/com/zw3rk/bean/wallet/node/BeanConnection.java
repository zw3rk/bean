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
package com.zw3rk.bean.wallet.node;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake.Result;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/**
 * A connection to a cardano-bean node over a Unix-domain socket.
 * Performs the N2C handshake and exposes channels for query, submit, and monitor protocols.
 *
 * <p>N2C protocol ids (not in MiniProtocolId enum — used as raw ints):
 * <ul>
 *   <li>0 — Handshake</li>
 *   <li>5 — LocalChainSync</li>
 *   <li>6 — LocalTxSubmission</li>
 *   <li>7 — LocalStateQuery</li>
 *   <li>9 — LocalTxMonitor</li>
 * </ul>
 */
public final class BeanConnection implements AutoCloseable {

  private static final Logger LOG = Logger.getLogger(BeanConnection.class.getName());

  /** N2C protocol ids. */
  public static final int PROTOCOL_HANDSHAKE = 0;
  public static final int PROTOCOL_LOCAL_CHAIN_SYNC = 5;
  public static final int PROTOCOL_LOCAL_TX_SUBMISSION = 6;
  public static final int PROTOCOL_LOCAL_STATE_QUERY = 7;
  public static final int PROTOCOL_LOCAL_TX_MONITOR = 9;

  private final Mux mux;
  private final long networkMagic;
  private final int negotiatedVersion;

  private BeanConnection(Mux mux, long networkMagic, int negotiatedVersion) {
    this.mux = mux;
    this.networkMagic = networkMagic;
    this.negotiatedVersion = negotiatedVersion;
  }

  /**
   * Connect to a cardano-bean node at the given Unix socket path.
   */
  public static BeanConnection connect(Path socketPath, long networkMagic) throws IOException {
    LOG.fine(() -> String.format("connect: socket=%s magic=%d", socketPath, networkMagic));
    if (!Files.exists(socketPath)) {
      LOG.severe(() -> String.format("socket file does not exist at %s", socketPath.toAbsolutePath()));
      throw new IOException("No such file or directory");
    }
    UnixDomainSocketAddress address = UnixDomainSocketAddress.of(socketPath);
    SocketChannel socketChannel = SocketChannel.open(StandardProtocolFamily.UNIX);
    socketChannel.connect(address);
    LOG.fine("socket connected, starting mux...");
    StreamBearer bearer = new StreamBearer(
        Channels.newInputStream(socketChannel),
        Channels.newOutputStream(socketChannel));
    Mux mux = new Mux(bearer);
    mux.start();

    MuxChannel handshake = mux.channel(PROTOCOL_HANDSHAKE);
    LOG.fine("N2C handshake...");
    Result result = NodeToClientHandshake.negotiate(handshake, networkMagic);
    if (!result.accepted()) {
      mux.close();
      throw new ProtocolException("N2C handshake refused: " + result.refuseReason());
    }
    LOG.info(() -> String.format("connected (version %d, magic %d)", result.version(), networkMagic));
    return new BeanConnection(mux, networkMagic, result.version());
  }

  public long networkMagic() {
    return networkMagic;
  }

  public int negotiatedVersion() {
    return negotiatedVersion;
  }

  /** A mux channel for LocalStateQuery (protocol 7). */
  public MuxChannel queryChannel() {
    return mux.channel(PROTOCOL_LOCAL_STATE_QUERY);
  }

  /** A mux channel for LocalTxSubmission (protocol 6). */
  public MuxChannel submitChannel() {
    return mux.channel(PROTOCOL_LOCAL_TX_SUBMISSION);
  }

  /** A mux channel for LocalTxMonitor (protocol 9). */
  public MuxChannel monitorChannel() {
    return mux.channel(PROTOCOL_LOCAL_TX_MONITOR);
  }

  @Override
  public void close() {
    mux.close();
  }
}
