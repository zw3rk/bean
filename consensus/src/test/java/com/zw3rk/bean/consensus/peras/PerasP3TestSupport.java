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
package com.zw3rk.bean.consensus.peras;

import java.util.Arrays;
import java.util.Map;

/** Shared deterministic fixtures for the Wave P3 Peras tests. */
final class PerasP3TestSupport {

  private PerasP3TestSupport() {}

  static byte[] hash32(int fill) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) fill);
    return hash;
  }

  static byte[] sig48(int fill) {
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) fill);
    return sig;
  }

  static PerasBoostedBlock boosted(long slot, int fill) {
    return PerasBoostedBlock.ofPoint(slot, hash32(fill));
  }

  /** Params with the given R/K/L/A/X; every other field at the consensus default shapes. */
  static PerasParams params(long r, long k, long l, long a, long x) {
    return new PerasParams(
        r, k, l, a, x, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 800);
  }

  static PerasCert cert(long round, long boostedSlot, int fill) {
    return new PerasCert(
        new PerasRoundNo(round),
        boosted(boostedSlot, fill),
        new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
        sig48(fill));
  }

  static PerasCert originCert(long round, int fill) {
    return new PerasCert(
        new PerasRoundNo(round),
        PerasBoostedBlock.origin(),
        new PerasCertVoters(Map.of(0, PerasVoteEligibilityProof.persistent())),
        sig48(fill));
  }

  static PerasVote vote(long round, long slot, int seat, int fill) {
    return new PerasVote(
        new PerasRoundNo(round),
        boosted(slot, fill),
        seat,
        PerasVoteEligibilityProof.persistent(),
        sig48(fill));
  }

  static PerasVote originVote(long round, int seat, int fill) {
    return new PerasVote(
        new PerasRoundNo(round),
        PerasBoostedBlock.origin(),
        seat,
        PerasVoteEligibilityProof.persistent(),
        sig48(fill));
  }

  static byte[] poolId(int fill) {
    byte[] poolId = new byte[28];
    Arrays.fill(poolId, (byte) fill);
    return poolId;
  }
}
