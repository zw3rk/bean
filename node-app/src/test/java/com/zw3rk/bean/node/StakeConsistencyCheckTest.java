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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.node.StakeConsistencyCheck.Result;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** #159 — the pure σ-exactness diff (live incremental stake vs the UTxO re-scan). */
class StakeConsistencyCheckTest {

  private static Credential cred(int b) {
    byte[] h = new byte[28];
    java.util.Arrays.fill(h, (byte) b);
    return Credential.keyHash(h);
  }

  @Test
  void exactWhenLiveEqualsScan() {
    Map<Credential, Long> m = Map.of(cred(1), 1_000_000L, cred(2), 5_000_000L);
    Result r = StakeConsistencyCheck.diff(m, Map.copyOf(m));
    assertTrue(r.exact(), "identical maps ⇒ invariant holds");
    assertEquals(0L, r.netDelta());
    assertEquals(0L, r.absDelta());
  }

  @Test
  void underCountIsANegativeNetDelta_theSigma159Symptom() {
    // The #158/#159 symptom: the incremental stake under-counts a credential vs the true UTxO,
    // dropping σ below the network's and false-rejecting a marginal leadership block.
    Credential whale = cred(0x9A);
    Map<Credential, Long> live = Map.of(whale, 11_186_900_733_243L);
    Map<Credential, Long> scan =
        Map.of(whale, 11_243_000_000_000L); // ~0.5% higher (the true value)
    Result r = StakeConsistencyCheck.diff(live, scan);
    assertFalse(r.exact());
    assertEquals(1, r.divergences().size());
    var d = r.divergences().get(0);
    assertEquals(whale, d.credential());
    assertEquals(
        11_186_900_733_243L - 11_243_000_000_000L, d.delta(), "live − scan < 0 (under-count)");
    assertEquals(d.delta(), r.netDelta());
    assertEquals(Math.abs(d.delta()), r.absDelta());
  }

  @Test
  void overCountIsAPositiveNetDelta() {
    // A missed CONSUME leaves a spent output in the incremental index ⇒ the credential over-counts.
    Result r = StakeConsistencyCheck.diff(Map.of(cred(3), 9_000_000L), Map.of(cred(3), 4_000_000L));
    assertEquals(5_000_000L, r.netDelta());
    assertEquals(5_000_000L, r.absDelta());
  }

  @Test
  void credentialPresentOnOnlyOneSideIsADivergence() {
    // Only in live (scan dropped it): a stale entry the incremental fold never consumed.
    Result onlyLive = StakeConsistencyCheck.diff(Map.of(cred(4), 7L), Map.of());
    assertEquals(7L, onlyLive.netDelta());
    // Only in scan (live missed a produce): an output the incremental fold never recorded.
    Result onlyScan = StakeConsistencyCheck.diff(Map.of(), Map.of(cred(5), 7L));
    assertEquals(-7L, onlyScan.netDelta());
  }

  @Test
  void netAndAbsoluteDeltasAggregateAcrossCredentials() {
    Map<Credential, Long> live = Map.of(cred(1), 100L, cred(2), 100L, cred(3), 100L);
    Map<Credential, Long> scan =
        Map.of(cred(1), 130L, cred(2), 80L, cred(3), 100L); // +(-30)+(+20)+0
    Result r = StakeConsistencyCheck.diff(live, scan);
    assertEquals(2, r.divergences().size(), "cred(3) matches, excluded");
    assertEquals(-10L, r.netDelta(), "(-30) + (+20)"); // live−scan: 100-130=-30, 100-80=+20
    assertEquals(50L, r.absDelta(), "|−30| + |+20|");
  }
}
