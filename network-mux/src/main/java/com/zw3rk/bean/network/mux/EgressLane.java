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
package com.zw3rk.bean.network.mux;

/**
 * Which egress lane an SDU travels in, mirroring ouroboros-network's {@code Lane} ({@code
 * network-mux/src/Network/Mux/Egress.hs:140} at {@code 2f1c154f}) and cardano-diffusion's lane rule
 * ({@code cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:53-60}):
 *
 * <ul>
 *   <li>{@link #DIRECT}: the node's own requests (initiator direction): charged to the budget on
 *       credit after the write, never waiting.
 *   <li>{@link #SLICE}: the tx bodies peers pull from us (TxSubmission2, initiator direction): a
 *       reserved share with its own bucket, charged to the budget.
 *   <li>{@link #SCHEDULED}: what the node serves (responder direction): ranked by tier in the
 *       budget's bucket.
 *   <li>{@link #UNSCHEDULED}: the handshake, which upstream runs on the bearer before the mux
 *       starts, so it never meets the scheduler.
 * </ul>
 */
public enum EgressLane {
  DIRECT,
  SLICE,
  SCHEDULED,
  UNSCHEDULED;

  /** The lane of an SDU of {@code protocolId} sent in the given direction (M-bit). */
  public static EgressLane of(int protocolId, boolean responder) {
    if (protocolId == MiniProtocolId.HANDSHAKE.number()) {
      return UNSCHEDULED;
    }
    if (responder) {
      return SCHEDULED;
    }
    return protocolId == MiniProtocolId.TX_SUBMISSION2.number() ? SLICE : DIRECT;
  }
}
