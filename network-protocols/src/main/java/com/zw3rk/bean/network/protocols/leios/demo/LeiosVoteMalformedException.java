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
package com.zw3rk.bean.network.protocols.leios.demo;

/**
 * A peer sent, for an RB in the vote window, a vote whose 48 flagged signature bytes are not a G1
 * point in the subgroup: rc-2026w47's {@code MalformedSignature}, on which the node disconnects the
 * peer ({@code LeiosNotifyMalformedVote}, {@code NodeToNode.hs:745-751} at d91b35575; rc-2026w46
 * fails the message's decode instead). Thrown by {@link LeiosRelayStore#putVotes} on the peer's
 * LeiosNotify loop, after the votes before it in the message were taken; an {@link
 * IllegalStateException}, as a vote that fails to decode is, so every loop ends the session the
 * same way.
 */
public final class LeiosVoteMalformedException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  /** The seat the malformed vote claimed. */
  private final int voterId;

  LeiosVoteMalformedException(DemoLeiosNotify.Vote vote) {
    super(
        "LeiosNotify vote for an in-window RB has a signature that is not a G1 point (seat "
            + vote.voterId()
            + ")");
    this.voterId = vote.voterId();
  }

  /** The seat the malformed vote claimed. */
  public int voterId() {
    return voterId;
  }
}
