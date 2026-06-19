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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for issue #38: bean's {@code LedgerState.poolRelays} (the pool → relays map used for
 * P2P ledger-peer discovery and the producer's relay self-check) must track <b>followed
 * re-registration certificates</b>, not only the bootstrap snapshot's seed.
 *
 * <p>The decode half is covered by {@code
 * StakeDelegationCertsTest#decodesPoolRegistrationWithASingleHostNameRelay_realCardanoCliCert};
 * this covers the <em>apply</em> half end-to-end ({@code applyStakeCerts → putPoolParams →
 * poolRelays}), including the fix to the old {@code if (!relays.isEmpty())} guard which silently
 * dropped a relay <em>change/removal</em> on a followed cert — a pool-registration certificate is
 * authoritative, so it must overwrite the seed (even to empty).
 */
final class Regression_38_poolrelays_from_followed_cert {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A {@code TxStakeCerts} carrying a single pool-registration certificate with {@code relays}. */
  private static TxStakeCerts poolRegCert(byte[] poolId, byte[] vrf, List<Relay> relays) {
    PoolParameters pp =
        new PoolParameters(1_000L, 340L, Ratio.of(1, 50), key(0x99), List.of(key(0x77)), relays);
    return new TxStakeCerts(
        List.of(), List.of(), List.of(), List.of(new PoolRegistration(poolId, vrf, pp)), List.of());
  }

  @Test
  void followedReRegistrationOverridesTheSnapshotSeededRelay() {
    byte[] poolId = filled(28, 0xAA);
    Relay stale = new Relay.Host("relay1.bean-pool.preview", 3001);
    Relay current = new Relay.Host("x.zw3rkpool.com", 3001);

    LedgerState s = new LedgerState();
    s.seedPoolRelays(Map.of(hex(poolId), List.of(stale)));
    assertEquals(List.of(stale), s.relaysOf(hex(poolId)), "snapshot seed present");

    s.applyStakeCerts(poolRegCert(poolId, filled(32, 0xBB), List.of(current)));
    assertEquals(
        List.of(current),
        s.relaysOf(hex(poolId)),
        "a followed re-registration's relay overrides the stale snapshot seed");
  }

  @Test
  void postSnapshotRegistrationAddsRelaysForAPreviouslyUnknownPool() {
    byte[] poolId = filled(28, 0xCC);
    Relay relay = new Relay.Host("x.zw3rkpool.com", 3001);

    LedgerState s = new LedgerState();
    assertEquals(List.of(), s.relaysOf(hex(poolId)), "unknown pool has no relays");

    s.applyStakeCerts(poolRegCert(poolId, filled(32, 0xDD), List.of(relay)));
    assertEquals(List.of(relay), s.relaysOf(hex(poolId)), "post-snapshot registration is tracked");
  }

  @Test
  void reRegistrationWithNoRelaysClearsTheStaleSeed() {
    // #38 guard fix: a re-registration declaring no dialable relay is authoritative and must clear
    // the seed — not silently keep the old address (the bug the old `if (!isEmpty())` guard
    // caused).
    byte[] poolId = filled(28, 0xEE);

    LedgerState s = new LedgerState();
    s.seedPoolRelays(Map.of(hex(poolId), List.of(new Relay.Host("old.example", 3001))));
    s.applyStakeCerts(poolRegCert(poolId, filled(32, 0x01), List.of()));
    assertEquals(
        List.of(),
        s.relaysOf(hex(poolId)),
        "re-registration with no relays clears stale discovery data");
  }

  @Test
  void aRegistrationDoesNotDisturbOtherPoolsRelays() {
    byte[] poolA = filled(28, 0x0A);
    byte[] poolB = filled(28, 0x0B);
    Relay relayA = new Relay.Host("a.example", 3001);

    LedgerState s = new LedgerState();
    s.seedPoolRelays(Map.of(hex(poolA), List.of(relayA)));
    s.applyStakeCerts(
        poolRegCert(poolB, filled(32, 0x02), List.of(new Relay.Host("b.example", 3001))));
    assertEquals(
        List.of(relayA),
        s.relaysOf(hex(poolA)),
        "pool A's relay is unaffected by pool B's registration");
  }
}
