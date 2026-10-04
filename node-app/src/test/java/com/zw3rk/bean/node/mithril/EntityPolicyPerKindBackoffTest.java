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

import com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2c, plan section 9 ruling: 3 attempts per beacon for every kind; backoff CTx 5/10/20 s, CDB
 * 10/20/40 s, CSD and MSD 60/300/900 s. Also: a long-gone attempt timestamp is not kept forever.
 */
final class EntityPolicyPerKindBackoffTest {

  @TempDir Path tmp;

  private static final class MutableClock extends Clock {
    Instant now = Instant.parse("2026-10-05T00:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private void assertSchedule(Beacon beacon, int firstSeconds, int secondSeconds) {
    MutableClock clock = new MutableClock();
    FileBeaconLedger ledger = new FileBeaconLedger(tmp.resolve(beacon.kind().wireTag()));
    EntityPolicy policy = new EntityPolicy(ledger, clock);
    String key = BeaconLedger.beaconKey(beacon);
    int[] schedule = {firstSeconds, secondSeconds};
    for (int attempt = 1; attempt <= 2; attempt++) {
      policy.recordAttemptStarted(beacon);
      ledger.record(beacon.kind(), key, TickOutcome.ERROR, attempt);
      Instant start = clock.now;
      int wait = schedule[attempt - 1];
      clock.now = start.plusSeconds(wait - 1);
      assertEquals(
          EntityPolicy.Admission.BACKOFF, policy.admit(beacon), beacon.kind() + " #" + attempt);
      clock.now = start.plusSeconds(wait);
      assertEquals(
          EntityPolicy.Admission.PROCEED, policy.admit(beacon), beacon.kind() + " #" + attempt);
    }
  }

  @Test
  void ctxBacksOffFiveThenTenSeconds() {
    assertSchedule(new Beacon.CardanoTransactions(659, 100), 5, 10);
  }

  @Test
  void cdbBacksOffTenThenTwentySeconds() {
    assertSchedule(new Beacon.CardanoDatabase(659, 5), 10, 20);
  }

  @Test
  void csdBacksOffSixtyThenThreeHundredSeconds() {
    assertSchedule(new Beacon.CardanoStakeDistribution(658), 60, 300);
  }

  @Test
  void msdBacksOffSixtyThenThreeHundredSeconds() {
    assertSchedule(new Beacon.MithrilStakeDistribution(659), 60, 300);
  }

  @Test
  void theThirdBackoffIsTheLongestPerKind() {
    assertEquals(List.of(20, 40, 900, 900), thirdBackoffs());
  }

  private static List<Integer> thirdBackoffs() {
    return List.of(
        EntityPolicy.backoffSeconds(SignedEntityKind.CARDANO_TRANSACTIONS, 3),
        EntityPolicy.backoffSeconds(SignedEntityKind.CARDANO_DATABASE, 3),
        EntityPolicy.backoffSeconds(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, 3),
        EntityPolicy.backoffSeconds(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION, 3));
  }

  @Test
  void anAttemptTimestampOlderThanTheLongestBackoffIsDropped() {
    MutableClock clock = new MutableClock();
    EntityPolicy policy = new EntityPolicy(new FileBeaconLedger(tmp.resolve("l")), clock);
    for (long i = 0; i < 100; i++) {
      policy.recordAttemptStarted(new Beacon.CardanoTransactions(659, i * 30));
    }
    clock.now = clock.now.plusSeconds(10);
    policy.recordAttemptStarted(new Beacon.CardanoTransactions(659, 99_000));
    assertEquals(101, policy.trackedAttemptCount(), "recent attempts are kept");

    clock.now = clock.now.plusSeconds(2 * 3600);
    policy.recordAttemptStarted(new Beacon.CardanoTransactions(659, 99_030));
    assertEquals(1, policy.trackedAttemptCount(), "only the fresh attempt is still tracked");
  }
}
