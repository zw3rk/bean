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
package com.zw3rk.bean.index.node;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.Optional;

/**
 * A pure node-to-client (N2C) client over a node's local Unix-domain socket (ADR-0011 — Tier-2 LSQ
 * + tx-submit proxy). It composes only {@code network-mux} + {@code network-protocols} primitives
 * (mux over a {@link StreamBearer}, the N2C {@link NodeToClientHandshake}, {@link
 * LocalTxSubmissionClient}, {@link LocalStateQuery}) — so bean-index stays a leaf and does not
 * depend on {@code node-app}/{@code bean-wallet}. It powers the UtxoRPC/Ogmios submit proxy and the
 * Tier-2 reward/stake queries the index cannot derive from the UTxO alone.
 *
 * <p>Not thread-safe: a single connection serializes its protocols. Open one per worker, or guard
 * shared use externally.
 */
public final class N2cClient implements TxSubmitter, AutoCloseable {

  private static final int WRITE_TIMEOUT_MS = 30_000;
  private static final int HANDSHAKE = 0;
  private static final int LOCAL_TX_SUBMISSION = 6;
  private static final int LOCAL_STATE_QUERY = 7;

  private final SocketChannel socket;
  private final Mux mux;
  private final int version;

  private N2cClient(SocketChannel socket, Mux mux, int version) {
    this.socket = socket;
    this.mux = mux;
    this.version = version;
  }

  /**
   * Connect to {@code socketPath}, run the N2C handshake for {@code networkMagic}, and return a
   * ready client. Throws on a refused handshake or a transport failure.
   */
  public static N2cClient connect(Path socketPath, long networkMagic) throws IOException {
    SocketChannel socket = SocketChannel.open(StandardProtocolFamily.UNIX);
    boolean ok = false;
    try {
      socket.connect(UnixDomainSocketAddress.of(socketPath.toString()));
      StreamBearer bearer =
          new StreamBearer(Channels.newInputStream(socket), Channels.newOutputStream(socket));
      Mux mux = new Mux(bearer, WRITE_TIMEOUT_MS, Mux.N2C_PROTOCOLS);
      mux.start();
      NodeToClientHandshake.Result r =
          NodeToClientHandshake.negotiate(mux.channel(HANDSHAKE), networkMagic);
      if (!r.accepted()) {
        mux.close();
        throw new IOException("N2C handshake refused: " + r.refuseReason());
      }
      ok = true;
      return new N2cClient(socket, mux, r.version());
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

  /**
   * Submit an era-wrapped {@code GenTx} over LocalTxSubmission. Returns {@link Optional#empty()} on
   * accept, or the raw CBOR rejection reason (the era-specific {@code ApplyTxErr}) on reject.
   */
  @Override
  public Optional<byte[]> submitTx(byte[] genTx) {
    LocalTxSubmissionMessage reply =
        LocalTxSubmissionClient.submit(mux.channel(LOCAL_TX_SUBMISSION), genTx);
    return switch (reply) {
      case LocalTxSubmissionMessage.AcceptTx ignored -> Optional.empty();
      case LocalTxSubmissionMessage.RejectTx rejected -> Optional.of(rejected.reason());
      default -> throw new IllegalStateException("unexpected LocalTxSubmission reply: " + reply);
    };
  }

  /**
   * Acquire the volatile tip, run one LocalStateQuery (see {@link LsqQueries}), release, and return
   * the raw result CBOR. Throws on an acquire/query failure.
   */
  public byte[] query(byte[] queryCbor) {
    MuxChannel ch = mux.channel(LOCAL_STATE_QUERY);
    ch.send(LocalStateQuery.acquireVolatileTip());
    LocalStateQueryMessage acquired = ch.receive(LocalStateQuery::decode);
    if (acquired instanceof LocalStateQueryMessage.Failure f) {
      throw new IllegalStateException("LSQ acquire failed (code " + f.code() + ")");
    }
    if (!(acquired instanceof LocalStateQueryMessage.Acquired)) {
      throw new IllegalStateException("expected Acquired, got " + acquired);
    }
    ch.send(LocalStateQuery.query(queryCbor));
    LocalStateQueryMessage result = ch.receive(LocalStateQuery::decode);
    ch.send(LocalStateQuery.release()); // server returns to Idle silently
    if (result instanceof LocalStateQueryMessage.Failure f) {
      throw new IllegalStateException("LSQ query failed (code " + f.code() + ")");
    }
    if (result instanceof LocalStateQueryMessage.Result res) {
      return res.resultCbor();
    }
    throw new IllegalStateException("expected Result, got " + result);
  }

  @Override
  public void close() {
    try {
      mux.close();
    } catch (RuntimeException ignored) {
      // best-effort; fall through to closing the socket
    }
    try {
      socket.close();
    } catch (IOException ignored) {
      // already closed / never opened
    }
  }
}
