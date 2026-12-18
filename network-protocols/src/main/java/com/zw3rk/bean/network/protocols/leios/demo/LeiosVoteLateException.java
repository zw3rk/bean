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
 * BF-4: a peer sent a late vote that {@link LeiosLateVoteGate} penalizes — past upstream's receive
 * deadline plus the grace ({@code ExnLeiosVoteTooLate}), or late with a signature that does not
 * verify under its seat's key (fresh, or a replay of one already proven invalid). Thrown by {@link
 * LeiosRelayStore#putVotes} on the peer's LeiosNotify loop after the on-time votes before it in the
 * message were taken; an {@link IllegalStateException}, like {@link LeiosVoteMalformedException},
 * so every loop ends the session the same way.
 */
public final class LeiosVoteLateException extends IllegalStateException {

  private static final long serialVersionUID = 1L;

  /** Why the vote ended the session. */
  private final LeiosLateVoteGate.Reason reason;

  /** The seat the vote claimed. */
  private final int voterId;

  LeiosVoteLateException(DemoLeiosNotify.Vote vote, LeiosLateVoteGate.Reason reason) {
    super(
        "LeiosNotify late vote ("
            + reason.label()
            + ", seat "
            + vote.voterId()
            + ") — ending the session");
    this.reason = reason;
    this.voterId = vote.voterId();
  }

  /** Why the vote ended the session. */
  public LeiosLateVoteGate.Reason reason() {
    return reason;
  }

  /** The seat the vote claimed. */
  public int voterId() {
    return voterId;
  }
}
