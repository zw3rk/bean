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
 * Whether a vote's announcing RB is one this node relays votes for: upstream's votable predicate
 * (rc-2026w47, ouroboros-consensus {@code 6cc1929e7} "Take Leios votes only for the newest blocks
 * of our chain", #2534).
 *
 * <p>Upstream checks it first in {@code LeiosVoteState.addVote}, before the duplicate check and
 * before any signature work; a vote that fails it returns {@code NotVotable} and is neither
 * verified, counted nor relayed, and the peer that sent it is kept. The node kernel supplies
 * {@code withinVoteWindow . take leiosVoteWindow . AF.toNewestFirst <$> getCurrentChain}: the
 * newest {@link #LEIOS_VOTE_WINDOW} block hashes of the current chain ({@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosVoteState.hs:152-158} and {@code
 * Ouroboros/Consensus/NodeKernel.hs:988-998} in ouroboros-consensus-diffusion, at {@code
 * d91b35575}).
 *
 * <p>Bean applies it to RELAYING only: {@link LeiosRelayStore#setVotable} makes the store forward
 * a peer's vote to downstream subscribers only while its point is votable, and only once while it
 * is. The local tally still sees every vote (see {@code LeiosProducerService.onDemoVotes}), because
 * rc-2026w46 counts votes for any point and a certificate is validated the same way under both
 * revisions.
 */
@FunctionalInterface
public interface LeiosVotable {

  /**
   * Upstream's {@code leiosVoteWindow}: how many of the newest blocks of the current chain take
   * votes. A constant in {@code LeiosVoteState.hs:152-153} (d91b35575), not a protocol parameter;
   * unrelated to the vote TIMING period of the same name ({@code LeiosVoteTiming.leiosVoteWindow},
   * update key 41).
   */
  int LEIOS_VOTE_WINDOW = 8;

  /** Whether votes naming announcing RB {@code rbHash} are taken now. Must not block for long. */
  boolean votable(byte[] rbHash);
}
