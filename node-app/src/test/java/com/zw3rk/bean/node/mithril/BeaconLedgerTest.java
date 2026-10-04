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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link BeaconLedger#beaconKey} and the interface's contract, exercised against a tiny in-memory
 * reference implementation (interface freeze S0, plan §4 I1). {@link BeaconLedger} itself is
 * implemented by MW1 in S1 (plan §5); this is not that implementation — it exists only so the
 * interface shape is proven callable and {@link #beaconKey} is proven to disambiguate the H2/REVIEW
 * §3 case that motivated keying on the full beacon rather than the epoch alone.
 */
final class BeaconLedgerTest {

  @Test
  void beaconKeyDistinguishesSameKindAtDifferentCoordinates() {
    // REVIEW §3 / H2: CardanoDatabase re-signs the SAME epoch at successive immutable-file numbers
    // — (658,9224) then (659,9224) are two distinct beacons that must not collide in the ledger.
    String k1 = BeaconLedger.beaconKey(new Beacon.CardanoDatabase(658, 9224));
    String k2 = BeaconLedger.beaconKey(new Beacon.CardanoDatabase(659, 9224));
    assertNotEquals(k1, k2);
  }

  @Test
  void beaconKeyIsStableAndEqualForEqualBeacons() {
    Beacon a = new Beacon.CardanoTransactions(659, 14022599);
    Beacon b = new Beacon.CardanoTransactions(659, 14022599);
    assertEquals(BeaconLedger.beaconKey(a), BeaconLedger.beaconKey(b));
  }

  @Test
  void beaconKeyDiffersAcrossKindsEvenWithTheSameEpoch() {
    Set<String> keys = new HashSet<>();
    keys.add(BeaconLedger.beaconKey(new Beacon.MithrilStakeDistribution(658)));
    keys.add(BeaconLedger.beaconKey(new Beacon.CardanoStakeDistribution(658)));
    assertEquals(2, keys.size(), "MSD(658) and CSD(658) must not share a ledger key");
  }

  /** The smallest possible {@link BeaconLedger}: in-memory, process-lifetime only. */
  private static final class InMemoryBeaconLedger implements BeaconLedger {
    private final Map<String, Integer> attempts = new HashMap<>();
    private final Set<String> terminal = new HashSet<>();

    private static String key(SignedEntityKind kind, String beaconKey) {
      return kind.wireTag() + "/" + beaconKey;
    }

    @Override
    public boolean handled(SignedEntityKind kind, String beaconKey) {
      return terminal.contains(key(kind, beaconKey));
    }

    @Override
    public void record(
        SignedEntityKind kind,
        String beaconKey,
        MithrilSignerLoop.TickOutcome outcome,
        int attempt) {
      String k = key(kind, beaconKey);
      attempts.put(k, attempt);
      if (outcome == MithrilSignerLoop.TickOutcome.SIGNED
          || outcome == MithrilSignerLoop.TickOutcome.LOTTERY_LOST) {
        terminal.add(k);
      }
    }

    @Override
    public int attempts(SignedEntityKind kind, String beaconKey) {
      return attempts.getOrDefault(key(kind, beaconKey), 0);
    }
  }

  @Test
  void referenceImplementationContractRoundTrips() {
    BeaconLedger ledger = new InMemoryBeaconLedger();
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    String key = BeaconLedger.beaconKey(beacon);

    assertFalse(ledger.handled(beacon.kind(), key));
    assertEquals(0, ledger.attempts(beacon.kind(), key));

    ledger.record(beacon.kind(), key, MithrilSignerLoop.TickOutcome.ERROR, 1);
    assertFalse(ledger.handled(beacon.kind(), key), "a retryable ERROR must not be terminal");
    assertEquals(1, ledger.attempts(beacon.kind(), key));

    ledger.record(beacon.kind(), key, MithrilSignerLoop.TickOutcome.SIGNED, 2);
    assertTrue(ledger.handled(beacon.kind(), key));
    assertEquals(2, ledger.attempts(beacon.kind(), key));
  }
}
