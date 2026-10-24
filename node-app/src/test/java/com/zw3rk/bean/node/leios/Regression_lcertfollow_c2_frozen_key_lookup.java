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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * L-CERTFOLLOW C2 at the join: {@link LeiosLedgerCertVerifier#frozenKeyLookup} keys the certificate
 * committee from the {@code set} snapshot's frozen {@code leios_key} and drops a key whose
 * registration is {@code maxKeyAge} epochs or more behind the committee's epoch (upstream {@code
 * selectLeiosCommittee}: honoured while {@code epoch < bksRegisteredIn + maxKeyAge}).
 */
final class Regression_lcertfollow_c2_frozen_key_lookup {

  private static final byte[] POOL = filled(28, 0xC2);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] leiosKey(int b) {
    return PoolParameters.encodeLeiosKey(filled(96, b), filled(48, b));
  }

  private static PoolParameters withKey(int b) {
    return new PoolParameters(
            1_000L, 340L, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of())
        .withLeiosKey(Optional.of(leiosKey(b)));
  }

  /** K1 registered in 300 (stamped 300), then K2 re-registered in 302; the ledger is in 302. */
  private static LedgerState inEpoch302() {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(LeiosPrototype.NONE);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, 300);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0xEA), withKey(0x01))),
            List.of()));
    s.tickEpoch();
    s.tickEpoch();
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(POOL, filled(32, 0xEA), withKey(0x02))),
            List.of()));
    return s;
  }

  private static Optional<byte[]> keyFor(Function<String, Optional<PoolParameters>> lookup) {
    return lookup.apply(POOL_HEX).flatMap(PoolParameters::rawLeiosKey);
  }

  /** (+) The frozen K1, not the live K2 — the lookup the old join (live params) got wrong. */
  @Test
  void theCommitteeIsKeyedFromTheFrozenKey() {
    LedgerState s = inEpoch302();
    assertArrayEquals(
        leiosKey(0x01),
        keyFor(LeiosLedgerCertVerifier.frozenKeyLookup(s, 302, 374)).orElseThrow(),
        "302's committee uses K1 frozen at the boundary into 301, not the live K2");
  }

  /** (−) Expiry: stamped 300, committee 302, maxKeyAge 2 → 302 ≥ 300 + 2 → keyless seat. */
  @Test
  void anExpiredKeyLeavesTheSeatKeyless() {
    LedgerState s = inEpoch302();
    assertTrue(keyFor(LeiosLedgerCertVerifier.frozenKeyLookup(s, 302, 2)).isEmpty(), "aged out");
    assertTrue(
        keyFor(LeiosLedgerCertVerifier.frozenKeyLookup(s, 302, 3)).isPresent(),
        "one epoch more of key age keeps it (302 < 300 + 3)");
    assertTrue(
        LeiosLedgerCertVerifier.frozenKeyLookup(s, 302, 2).apply(POOL_HEX).isPresent(),
        "the pool keeps its parameters — and its seat — only the key goes");
  }
}
