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

import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/**
 * A pure node-to-client (N2C) client over a node's local Unix-domain socket (ADR-0011 — Tier-2 LSQ
 * + tx-submit proxy). It delegates the socket, mux, handshake, and mini-protocol lifecycle to
 * {@link NodeToClientSession}, while keeping index-specific failure and submission-result mapping
 * local. bean-index therefore stays a leaf and does not depend on {@code node-app}/{@code
 * bean-wallet}. It powers the UtxoRPC/Ogmios submit proxy and the Tier-2 reward/stake queries the
 * index cannot derive from the UTxO alone.
 *
 * <p>The shared session serializes calls within each mini-protocol while allowing distinct
 * mini-protocols to run concurrently.
 */
public final class N2cClient implements TxSubmitter, AutoCloseable {

  private final NodeToClientSession session;

  private N2cClient(NodeToClientSession session) {
    this.session = session;
  }

  /**
   * Connect to {@code socketPath}, run the N2C handshake for {@code networkMagic}, and return a
   * ready client. Throws on a refused handshake or a transport failure.
   */
  public static N2cClient connect(Path socketPath, long networkMagic) throws IOException {
    return new N2cClient(NodeToClientSession.connect(socketPath, networkMagic));
  }

  /** The negotiated N2C protocol version. */
  public int negotiatedVersion() {
    return session.negotiatedVersion();
  }

  /**
   * Submit an era-wrapped {@code GenTx} over LocalTxSubmission. Returns {@link Optional#empty()} on
   * accept, or the raw CBOR rejection reason (the era-specific {@code ApplyTxErr}) on reject.
   */
  @Override
  public Optional<byte[]> submitTx(byte[] genTx) {
    return switch (session.submit(genTx)) {
      case NodeToClientSession.SubmissionResult.Accepted ignored -> Optional.empty();
      case NodeToClientSession.SubmissionResult.Rejected rejected ->
          Optional.of(rejected.reasonCbor());
    };
  }

  /**
   * Acquire the volatile tip, run one LocalStateQuery (see {@link LsqQueries}), release, and return
   * the raw result CBOR. Throws on an acquire/query failure, preserving the adapter's established
   * stage-specific messages.
   */
  public byte[] query(byte[] queryCbor) {
    return switch (session.query(queryCbor)) {
      case NodeToClientSession.QueryResult.Success success -> success.resultCbor();
      case NodeToClientSession.QueryResult.Failure failure ->
          throw new IllegalStateException(
              "LSQ "
                  + switch (failure.stage()) {
                    case ACQUIRE -> "acquire";
                    case QUERY -> "query";
                  }
                  + " failed (code "
                  + failure.code()
                  + ")");
    };
  }

  @Override
  public void close() {
    session.close();
  }
}
