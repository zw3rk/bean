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
package com.zw3rk.bean.network.protocols.localtxsubmission;

import com.zw3rk.bean.network.mux.MuxChannel;

/**
 * The initiator (client) side of LocalTxSubmission — the role {@code cardano-cli} plays. Submit an
 * era-wrapped GenTx and read the verdict, then optionally close with {@code MsgDone}. Exists chiefly
 * for loopback tests of the responder.
 */
public final class LocalTxSubmissionClient {

  private LocalTxSubmissionClient() {}

  /** Send {@code MsgSubmitTx} and return the server's {@code MsgAcceptTx} / {@code MsgRejectTx}. */
  public static LocalTxSubmissionMessage submit(MuxChannel channel, byte[] genTx) {
    channel.send(LocalTxSubmission.submitTx(genTx));
    return channel.receive(LocalTxSubmission::decode);
  }

  /** Send {@code MsgDone} to close the protocol. */
  public static void done(MuxChannel channel) {
    channel.send(LocalTxSubmission.done());
  }
}
