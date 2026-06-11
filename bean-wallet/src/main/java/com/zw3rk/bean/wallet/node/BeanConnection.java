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
 * A connection to a cardano-bean node over a Unix-domain socket. Performs the N2C handshake and
 * exposes channels for query, submit, and monitor protocols.
 *
 * <p>N2C protocol ids (not in MiniProtocolId enum — used as raw ints):
 *
 * <ul>
 *   <li>0 — Handshake
 *   <li>5 — LocalChainSync
 *   <li>6 — LocalTxSubmission
 *   <li>7 — LocalStateQuery
 *   <li>9 — LocalTxMonitor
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

  /**
   * Conservative upper bound on a Unix-domain socket address path. {@code sockaddr_un.sun_path} is
   * 104 bytes on macOS (108 on Linux), including the NUL terminator. We treat 104 as the ceiling so
   * the same path works on both platforms.
   */
  static final int SUN_PATH_MAX = 104;

  private final Mux mux;
  private final long networkMagic;
  private final int negotiatedVersion;

  private BeanConnection(Mux mux, long networkMagic, int negotiatedVersion) {
    this.mux = mux;
    this.networkMagic = networkMagic;
    this.negotiatedVersion = negotiatedVersion;
  }

  /**
   * Pick the shortest representation of {@code socketPath} that still addresses the same socket.
   * The OS caps a socket address at {@link #SUN_PATH_MAX} bytes ({@code sun_path}), independent of
   * the (much larger) filesystem path limit, so a deeply-nested path — e.g. a git worktree under
   * {@code .claude/worktrees/...} — can be a valid file yet too long to bind/connect. The kernel
   * resolves a <em>relative</em> socket path against the process working directory at connect time,
   * so the relative form reaches the same inode with a shorter address. Returns whichever of {the
   * path as given, its form relative to the CWD} has the smaller byte length.
   */
  static Path shortestSocketPath(Path socketPath) {
    Path best = socketPath;
    int bestLen = socketPathBytes(socketPath);
    try {
      Path cwd = Path.of("").toAbsolutePath();
      Path relative = cwd.relativize(socketPath.toAbsolutePath().normalize());
      if (socketPathBytes(relative) < bestLen) {
        best = relative;
      }
    } catch (IllegalArgumentException differentRoots) {
      // No relative path exists between the two (e.g. distinct roots) — keep the path as given.
    }
    return best;
  }

  /** Byte length of a path's string form — what {@code sun_path} actually measures (UTF-8). */
  private static int socketPathBytes(Path path) {
    return path.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
  }

  /** Connect to a cardano-bean node at the given Unix socket path. */
  public static BeanConnection connect(Path socketPath, long networkMagic) throws IOException {
    LOG.fine(() -> String.format("connect: socket=%s magic=%d", socketPath, networkMagic));
    if (!Files.exists(socketPath)) {
      LOG.severe(
          () -> String.format("socket file does not exist at %s", socketPath.toAbsolutePath()));
      throw new IOException("No such file or directory");
    }
    // Shorten the address if a deep path would overflow sun_path (see shortestSocketPath).
    Path connectPath = shortestSocketPath(socketPath);
    if (socketPathBytes(connectPath) >= SUN_PATH_MAX) {
      LOG.warning(
          () ->
              String.format(
                  "socket path is %d bytes, at/over the ~%d-byte OS limit; run the node and wallet"
                      + " from a shorter directory or pass a shorter --socket: %s",
                  socketPathBytes(connectPath), SUN_PATH_MAX, connectPath));
    }
    UnixDomainSocketAddress address = UnixDomainSocketAddress.of(connectPath.toString());
    SocketChannel socketChannel = SocketChannel.open(StandardProtocolFamily.UNIX);
    socketChannel.connect(address);
    LOG.fine("socket connected, starting mux...");
    StreamBearer bearer =
        new StreamBearer(
            Channels.newInputStream(socketChannel), Channels.newOutputStream(socketChannel));
    Mux mux = new Mux(bearer);
    mux.start();

    MuxChannel handshake = mux.channel(PROTOCOL_HANDSHAKE);
    LOG.fine("N2C handshake...");
    Result result = NodeToClientHandshake.negotiate(handshake, networkMagic);
    if (!result.accepted()) {
      mux.close();
      throw new ProtocolException("N2C handshake refused: " + result.refuseReason());
    }
    LOG.info(
        () -> String.format("connected (version %d, magic %d)", result.version(), networkMagic));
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

  /** A mux channel for LocalChainSync (protocol 5) — stream whole blocks the node follows. */
  public MuxChannel chainSyncChannel() {
    return mux.channel(PROTOCOL_LOCAL_CHAIN_SYNC);
  }

  @Override
  public void close() {
    mux.close();
  }
}
