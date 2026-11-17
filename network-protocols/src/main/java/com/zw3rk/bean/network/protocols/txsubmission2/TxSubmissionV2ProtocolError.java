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
package com.zw3rk.bean.network.protocols.txsubmission2;

import com.zw3rk.bean.network.protocols.ProtocolException;

/**
 * A provider's violation as the tx-submission V2 inbound names it: upstream's {@code
 * TxSubmissionProtocolError} (ouroboros-network {@code 2f1c154f} {@code
 * Inbound/V2/Types.hs:1129-1157}). It ends this mini-protocol, attributed to the peer, as every
 * {@link ProtocolException} the responder raises.
 */
public final class TxSubmissionV2ProtocolError extends ProtocolException {

  /** The errors, each with upstream's constructor name. */
  public enum Kind {
    /**
     * A {@code MsgReplyTxs} body for a txid not requested ({@code V2.hs:386-391}); a txid twice is
     * one body, the last, and no violation (RV4).
     */
    TX_NOT_REQUESTED("ProtocolErrorTxNotRequested"),
    /** More txids than requested in a {@code MsgReplyTxIds} ({@code V2.hs:362-363, 395-396}). */
    TX_IDS_NOT_REQUESTED("ProtocolErrorTxIdsNotRequested"),
    /** A delivered size off the advertised one by more than 32 bytes ({@code V2.hs:412-415}). */
    TX_SIZE_ERROR("ProtocolErrorTxSizeError");

    private final String upstreamName;

    Kind(String upstreamName) {
      this.upstreamName = upstreamName;
    }

    /** Upstream's constructor name. */
    public String upstreamName() {
      return upstreamName;
    }
  }

  private final Kind kind;

  public TxSubmissionV2ProtocolError(Kind kind, String detail) {
    super(kind.upstreamName() + ": " + detail);
    this.kind = kind;
  }

  /** Which of upstream's errors this is. */
  public Kind kind() {
    return kind;
  }
}
