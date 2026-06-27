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

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;

/**
 * A minimal N2C LocalStateQuery <b>client</b> over a node's local Unix-domain socket, for the
 * staking-query cross-check tooling (n2c-staking-queries I6). It does <em>not</em> reimplement the
 * protocol: it composes only the existing {@code network-mux} + {@code network-protocols}
 * primitives — the mux over a {@link StreamBearer}, the N2C {@link NodeToClientHandshake}, and the
 * {@link LocalStateQuery} message codec — exactly as {@code bean-index}'s {@code N2cClient} does,
 * but in {@code node-app} so the capture tool needs no dependency on {@code bean-index}.
 *
 * <p>The point of this client is byte-fidelity: {@link #queryRaw} returns the <b>verbatim {@code
 * MsgResult} payload CBOR</b> the server emitted — the bytes the {@link LocalStateQueryServer}
 * appended after the {@code [4, …]} message tag, i.e. the dispatcher's full reply (the {@code [1,
 * result]} QueryIfCurrent success envelope). Nothing is re-encoded, so a captured golden and a
 * locally-built reply can be compared byte-for-byte.
 *
 * <p>Not thread-safe: one connection serializes its query rounds. Acquire the volatile tip once,
 * run any number of queries (re-acquiring is unnecessary for these read-only staking queries),
 * release, and close.
 */
public final class StakingQueryClient implements AutoCloseable {

  private static final int WRITE_TIMEOUT_MS = 30_000;
  private static final int HANDSHAKE = 0;
  private static final int LOCAL_STATE_QUERY = 7;

  private final SocketChannel socket;
  private final Mux mux;
  private final int version;
  private boolean acquired;

  private StakingQueryClient(SocketChannel socket, Mux mux, int version) {
    this.socket = socket;
    this.mux = mux;
    this.version = version;
  }

  /**
   * Connect to {@code socketPath}, run the N2C handshake for {@code networkMagic}, and return a
   * ready client. Throws on a refused handshake or a transport failure.
   */
  public static StakingQueryClient connect(Path socketPath, long networkMagic) throws IOException {
    SocketChannel socket = SocketChannel.open(StandardProtocolFamily.UNIX);
    boolean ok = false;
    try {
      socket.connect(UnixDomainSocketAddress.of(socketPath.toString()));
      StreamBearer bearer =
          new StreamBearer(Channels.newInputStream(socket), Channels.newOutputStream(socket));
      // An N2C client may only address N2C mini-protocols (mux allow-list, MUX-A2).
      Mux mux = new Mux(bearer, WRITE_TIMEOUT_MS, Mux.N2C_PROTOCOLS);
      mux.start();
      NodeToClientHandshake.Result r =
          NodeToClientHandshake.negotiate(mux.channel(HANDSHAKE), networkMagic);
      if (!r.accepted()) {
        mux.close();
        throw new IOException("N2C handshake refused: " + r.refuseReason());
      }
      ok = true;
      return new StakingQueryClient(socket, mux, r.version());
    } finally {
      if (!ok) {
        socket.close();
      }
    }
  }

  /** The negotiated N2C protocol version. */
  public int negotiatedVersion() {
    return version;
  }

  /** Acquire the volatile chain tip (idempotent — a no-op once acquired on this connection). */
  public void acquireTip() {
    if (acquired) {
      return;
    }
    MuxChannel ch = mux.channel(LOCAL_STATE_QUERY);
    ch.send(LocalStateQuery.acquireVolatileTip());
    LocalStateQueryMessage reply = ch.receive(LocalStateQuery::decode);
    if (reply instanceof LocalStateQueryMessage.Failure f) {
      throw new IllegalStateException("LSQ acquire failed (code " + f.code() + ")");
    }
    if (!(reply instanceof LocalStateQueryMessage.Acquired)) {
      throw new IllegalStateException("expected Acquired, got " + reply);
    }
    acquired = true;
  }

  /**
   * Run one staking query (the full {@code BlockQuery → QueryIfCurrent → era → inner} CBOR built by
   * {@link StakingLsqQueries}) and return the <b>raw {@code MsgResult} payload CBOR</b> verbatim —
   * the dispatcher's reply (the {@code [1, result]} QueryIfCurrent success envelope). Auto-acquires
   * the tip on the first call. Throws if the server answers {@code MsgFailure} (an unsupported /
   * failed query, I0) rather than a result — so a cross-check sees a clear error, never silent
   * bytes.
   */
  public byte[] queryRaw(byte[] queryCbor) {
    acquireTip();
    MuxChannel ch = mux.channel(LOCAL_STATE_QUERY);
    ch.send(LocalStateQuery.query(queryCbor));
    LocalStateQueryMessage reply = ch.receive(LocalStateQuery::decode);
    if (reply instanceof LocalStateQueryMessage.Failure f) {
      throw new IllegalStateException(
          "LSQ query failed (server sent MsgFailure code " + f.code() + ")");
    }
    if (reply instanceof LocalStateQueryMessage.Result res) {
      return res.resultCbor(); // the verbatim MsgResult payload (dispatcher's [1, result])
    }
    throw new IllegalStateException("expected MsgResult, got " + reply);
  }

  /** Release the acquired state and close the LSQ protocol (best-effort), then the connection. */
  @Override
  public void close() {
    try {
      if (acquired) {
        MuxChannel ch = mux.channel(LOCAL_STATE_QUERY);
        ch.send(LocalStateQuery.release()); // back to Idle (no reply)
        ch.send(LocalStateQuery.done()); // close the protocol
      }
    } catch (RuntimeException ignored) {
      // best-effort protocol teardown; the mux/socket close below is authoritative
    }
    try {
      mux.close();
    } catch (RuntimeException ignored) {
      // best-effort
    }
    try {
      socket.close();
    } catch (IOException ignored) {
      // already closed / never opened
    }
  }
}
