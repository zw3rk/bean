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
package com.zw3rk.bean.index.leios;

import java.util.Arrays;

/** Number of distinct EB votes by a voter over a queried slot range. */
public record VoterParticipation(byte[] voter, long votes)
    implements Comparable<VoterParticipation> {

  public VoterParticipation {
    voter = LeiosBytes.copyNonEmpty(voter, "voter");
    if (votes < 0) {
      throw new IllegalArgumentException("votes must be non-negative: " + votes);
    }
  }

  @Override
  public byte[] voter() {
    return voter.clone();
  }

  @Override
  public int compareTo(VoterParticipation other) {
    return LeiosBytes.compare(voter, other.voter);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof VoterParticipation other
        && votes == other.votes
        && Arrays.equals(voter, other.voter);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(voter) + Long.hashCode(votes);
  }
}
