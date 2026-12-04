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
package com.zw3rk.bean.consensus.leios;

import java.util.Arrays;

/**
 * One committee vote as {@link LeiosVoteTally} consumes it: the announcing RB header hash the vote
 * binds, the {@code voter_id} seat it claims in the <b>network's</b> committee ordering, and the
 * 48-byte BLS signature over {@link LeiosVoteTally#signableMessage(byte[])}.
 *
 * <p><b>Why consensus owns this record.</b> The bytes arrive as {@code DemoLeiosNotify.Vote}, a
 * <em>pre-freeze</em> record from the network layer's Leios demo-wire package: that package
 * deliberately does not stabilize the Leios message hierarchy, and its byte codecs are gated on the
 * CIP-0164 CDDL freeze (ADR-0035). Taking that record in a consensus signature made every testnet
 * wire respin a change to a core consensus module. The tally needs exactly the three fields below
 * and nothing the wire form carries around them, so the adapter that knows about the wire — {@code
 * node-app}'s {@code LeiosProducerService} — converts at the boundary and consensus is insulated
 * from the churn.
 *
 * <p>Field-for-field identical to the wire record by construction, so the conversion is a copy and
 * this refactor moves no behaviour.
 */
public record CastVote(byte[] rbHash, int voterId, byte[] signature) {

  public CastVote {
    rbHash = rbHash.clone();
    signature = signature.clone();
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] rbHash() {
    return rbHash;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] signature() {
    return signature;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof CastVote v
        && v.voterId == voterId
        && Arrays.equals(v.rbHash, rbHash)
        && Arrays.equals(v.signature, signature);
  }

  @Override
  public int hashCode() {
    return 31 * (31 * Integer.hashCode(voterId) + Arrays.hashCode(rbHash))
        + Arrays.hashCode(signature);
  }
}
