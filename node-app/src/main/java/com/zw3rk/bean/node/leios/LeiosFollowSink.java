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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.util.List;

/**
 * The application-side hook for {@link LeiosFollow}: receives the Leios artifacts the follow loop
 * pulls from a peer — fetched Endorser Blocks (with their referenced transaction bytes) and committee
 * votes. The implementation is where the {@code consensus/leios} machinery is composed: verify the
 * EB's certificate ({@code EbCertVerifier}) against the epoch committee, validate + apply the
 * referenced transactions to the ledger ({@code LeiosEbApplicator}), and collect votes ({@code
 * EbCertifier}).
 *
 * <p>Kept deliberately small so {@link LeiosFollow} (the network plumbing) stays independent of the
 * ledger: the live, byte-exact apply path is supplied by the implementation once {@code
 * ledger-dijkstra} + the testnet CDDL land (M8.1/M8.2). Callbacks run on the follow's virtual
 * threads; implementations must be thread-safe or confine their state.
 */
public interface LeiosFollowSink {

  /** A fetched Endorser Block and the raw bytes of the transactions it references. */
  void ebFetched(EndorserBlock eb, List<byte[]> referencedTxs);

  /** A committee vote received from the peer (feed it to certificate building / observation). */
  void voteReceived(LeiosVote vote);

  /** An EB announcement was seen (before it is fetched). Default no-op; override for observability. */
  default void announced(LeiosAnnounce.BlockAnnouncement announcement) {}
}
