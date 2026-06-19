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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import java.io.IOException;
import java.nio.file.Path;

/**
 * Submits a signed Conway transaction to a local node over the N2C LocalTxSubmission protocol: wrap
 * it as a {@code GenTx} (the Conway era tag, from the {@link Era} registry), connect to the node's
 * Unix socket, submit, and return the node's reply.
 *
 * <p>The single place the wallet's send paths reach the node — shared by the simple {@code
 * SendPanel} send and the coin-control {@code UtxoGraphView} send, which each previously
 * hand-rolled this identical sequence. Keeping the raw socket I/O here (rather than inline in the
 * FX views) follows the review's "extract a WalletSubmitter" recommendation and keeps the UI free
 * of network plumbing.
 */
public final class WalletSubmitter {

  private WalletSubmitter() {}

  /**
   * Wrap {@code signedTx} (a full signed Conway transaction) as an N2C {@code GenTx} and submit it
   * over {@code socket}, returning the node's {@link LocalTxSubmissionMessage} (an {@code AcceptTx}
   * or a {@code RejectTx} carrying the era error). Blocking network I/O — call off the UI thread.
   */
  public static LocalTxSubmissionMessage submit(byte[] signedTx, Path socket) throws IOException {
    byte[] genTx =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeEncoded(signedTx)
            .toByteArray();
    try (BeanConnection conn = BeanConnection.connect(socket, 2)) {
      return LocalTxSubmissionClient.submit(conn.submitChannel(), genTx);
    }
  }
}
