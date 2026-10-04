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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilSignerLoop.TickOutcome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link FileBeaconLedger} — the MW1 implementation of {@link BeaconLedger} (plan §4 I1, §5 MW1):
 * persisted under {@code <db>/mithril/ledger}, keyed on the full beacon (H2/REVIEW §3), recording
 * lottery-lost and terminal outcomes so a beacon already dealt with is never recomputed every tick,
 * and surviving a process restart (the gate in plan §5's MW1 row).
 */
final class FileBeaconLedgerTest {

  @TempDir Path tmp;

  private Path ledgerDir() {
    return tmp.resolve("mithril").resolve("ledger");
  }

  @Test
  void freshLedgerHasNothingHandled() {
    BeaconLedger ledger = new FileBeaconLedger(ledgerDir());
    Beacon beacon = new Beacon.MithrilStakeDistribution(659);
    String key = BeaconLedger.beaconKey(beacon);
    assertFalse(ledger.handled(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION, key));
    assertEquals(0, ledger.attempts(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION, key));
  }

  @Test
  void aRetryableErrorIsNotTerminal() {
    BeaconLedger ledger = new FileBeaconLedger(ledgerDir());
    Beacon beacon = new Beacon.CardanoStakeDistribution(658);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 1);
    assertFalse(ledger.handled(beacon.kind(), key));
    assertEquals(1, ledger.attempts(beacon.kind(), key));
  }

  @Test
  void signedIsTerminalImmediately() {
    BeaconLedger ledger = new FileBeaconLedger(ledgerDir());
    Beacon beacon = new Beacon.MithrilStakeDistribution(659);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.SIGNED, 1);
    assertTrue(ledger.handled(beacon.kind(), key));
  }

  @Test
  void lotteryLostIsTerminal() {
    // H2: upstream marks a beacon handled even on LOTTERY_LOST, so the expensive recompute (e.g. a
    // CardanoDatabase digest) is never repeated every tick for the rest of the beacon's open
    // window.
    BeaconLedger ledger = new FileBeaconLedger(ledgerDir());
    Beacon beacon = new Beacon.CardanoDatabase(659, 9233);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.LOTTERY_LOST, 1);
    assertTrue(ledger.handled(beacon.kind(), key));
  }

  @Test
  void threeAttemptsExhaustTheBeaconEvenWithoutATerminalOutcome() {
    // REVIEW M8: at most 3 attempts with backoff per (type, beacon); the 3rd exhausts it.
    BeaconLedger ledger = new FileBeaconLedger(ledgerDir());
    Beacon beacon = new Beacon.CardanoTransactions(659, 14022599);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 1);
    assertFalse(ledger.handled(beacon.kind(), key));
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 2);
    assertFalse(ledger.handled(beacon.kind(), key));
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 3);
    assertTrue(ledger.handled(beacon.kind(), key), "3 attempts must exhaust the beacon");
    assertEquals(3, ledger.attempts(beacon.kind(), key));
  }

  @Test
  void aTerminalBeaconCannotBeUnhandled() {
    // BeaconLedger#record's javadoc contract: calling record again after a terminal outcome must
    // never "un-handle" the beacon.
    BeaconLedger ledger = new FileBeaconLedger(ledgerDir());
    Beacon beacon = new Beacon.MithrilStakeDistribution(659);
    String key = BeaconLedger.beaconKey(beacon);
    ledger.record(beacon.kind(), key, TickOutcome.SIGNED, 1);
    assertTrue(ledger.handled(beacon.kind(), key));
    ledger.record(beacon.kind(), key, TickOutcome.ERROR, 99);
    assertTrue(ledger.handled(beacon.kind(), key), "a terminal beacon must stay handled");
  }

  @Test
  void sameKindAtDifferentBeaconCoordinatesDoNotCollide() {
    // H2/REVIEW §3: CardanoDatabase re-signs the SAME epoch at successive immutable-file numbers.
    BeaconLedger ledger = new FileBeaconLedger(ledgerDir());
    Beacon first = new Beacon.CardanoDatabase(658, 9224);
    Beacon second = new Beacon.CardanoDatabase(659, 9224);
    ledger.record(first.kind(), BeaconLedger.beaconKey(first), TickOutcome.SIGNED, 1);
    assertTrue(ledger.handled(first.kind(), BeaconLedger.beaconKey(first)));
    assertFalse(ledger.handled(second.kind(), BeaconLedger.beaconKey(second)));
  }

  @Test
  void survivesRestart() {
    Path dir = ledgerDir();
    Beacon signedBeacon = new Beacon.MithrilStakeDistribution(659);
    Beacon partialBeacon = new Beacon.CardanoStakeDistribution(658);
    {
      BeaconLedger first = new FileBeaconLedger(dir);
      first.record(
          signedBeacon.kind(), BeaconLedger.beaconKey(signedBeacon), TickOutcome.SIGNED, 1);
      first.record(
          partialBeacon.kind(), BeaconLedger.beaconKey(partialBeacon), TickOutcome.ERROR, 2);
    }
    // A brand-new instance over the same directory — simulating a node restart.
    BeaconLedger reopened = new FileBeaconLedger(dir);
    assertTrue(
        reopened.handled(signedBeacon.kind(), BeaconLedger.beaconKey(signedBeacon)),
        "a SIGNED outcome must survive restart");
    assertFalse(
        reopened.handled(partialBeacon.kind(), BeaconLedger.beaconKey(partialBeacon)),
        "a non-terminal ERROR must survive restart as non-terminal");
    assertEquals(2, reopened.attempts(partialBeacon.kind(), BeaconLedger.beaconKey(partialBeacon)));
  }

  @Test
  void toleratesATornFinalLineFromACrashMidAppend() throws IOException {
    Path dir = ledgerDir();
    Files.createDirectories(dir);
    Beacon beacon = new Beacon.MithrilStakeDistribution(659);
    {
      BeaconLedger first = new FileBeaconLedger(dir);
      first.record(beacon.kind(), BeaconLedger.beaconKey(beacon), TickOutcome.ERROR, 1);
    }
    // Simulate a crash mid-write: append a truncated, unparsable fragment after the last good line.
    Files.writeString(
        dir.resolve("entries.log"),
        "MithrilStakeDistribution SIG",
        java.nio.file.StandardOpenOption.APPEND);
    BeaconLedger reopened = new FileBeaconLedger(dir);
    assertEquals(1, reopened.attempts(beacon.kind(), BeaconLedger.beaconKey(beacon)));
    assertFalse(reopened.handled(beacon.kind(), BeaconLedger.beaconKey(beacon)));
  }

  @Test
  void aTornFinalLineIsTruncatedSoANextAppendAndASecondReopenBothSucceed() throws IOException {
    // Supervisor review (this round): load() dropped a torn final line in memory but never
    // truncated it from the FILE, so the next appendLine (APPEND mode) landed on the same physical
    // line as the torn fragment — a merged line that fails to parse on the NEXT reopen (loud
    // IllegalStateException, or a silently lost record if it happened to be the new last line).
    // This extends toleratesATornFinalLineFromACrashMidAppend (which never appends again) through
    // exactly that second append and second reopen.
    Path dir = ledgerDir();
    Files.createDirectories(dir);
    Beacon firstBeacon = new Beacon.MithrilStakeDistribution(659);
    Beacon secondBeacon = new Beacon.MithrilStakeDistribution(660);
    {
      BeaconLedger first = new FileBeaconLedger(dir);
      first.record(firstBeacon.kind(), BeaconLedger.beaconKey(firstBeacon), TickOutcome.ERROR, 1);
    }
    // Simulate a crash mid-write: append a truncated, unparsable fragment after the last good line.
    Files.writeString(
        dir.resolve("entries.log"),
        "MithrilStakeDistribution SIG",
        java.nio.file.StandardOpenOption.APPEND);

    BeaconLedger reopened = new FileBeaconLedger(dir);
    reopened.record(
        secondBeacon.kind(), BeaconLedger.beaconKey(secondBeacon), TickOutcome.ERROR, 1);

    // The real assertion: a SECOND reopen must see both records and must not throw.
    BeaconLedger reopenedAgain = new FileBeaconLedger(dir);
    assertEquals(
        1, reopenedAgain.attempts(firstBeacon.kind(), BeaconLedger.beaconKey(firstBeacon)));
    assertEquals(
        1, reopenedAgain.attempts(secondBeacon.kind(), BeaconLedger.beaconKey(secondBeacon)));
  }

  @Test
  void aLineMissingOnlyItsTrailingSeparatorIsNotSafeToAppendAfter() throws IOException {
    // Supervisor review (this round, blocking #1): a crash can tear the write exactly BEFORE the
    // trailing line-separator byte, leaving a last line whose CONTENT is complete and parses fine.
    // round-2's torn-tail fix only triggers on a PARSE FAILURE, so load() kept this line as-is and
    // never truncated it. The next appendLine (StandardOpenOption.APPEND) then lands on the same
    // physical line as this one with no separator between them. A SECOND reopen must see both
    // records; the pre-fix behaviour instead merges the two lines into one unparsable line, which
    // the existing torn-tail path then silently drops as a whole -- losing BOTH records.
    Path dir = ledgerDir();
    Files.createDirectories(dir);
    Beacon firstBeacon = new Beacon.MithrilStakeDistribution(659);
    Beacon secondBeacon = new Beacon.CardanoStakeDistribution(658);
    {
      BeaconLedger first = new FileBeaconLedger(dir);
      first.record(firstBeacon.kind(), BeaconLedger.beaconKey(firstBeacon), TickOutcome.SIGNED, 1);
    }
    // Simulate a crash that wrote the full record but never got to write the trailing separator
    // byte: strip exactly the trailing System.lineSeparator() bytes, leaving the content intact.
    Path log = dir.resolve("entries.log");
    String withSeparator = Files.readString(log);
    assertTrue(
        withSeparator.endsWith(System.lineSeparator()), "test setup: must end in a separator");
    String withoutSeparator =
        withSeparator.substring(0, withSeparator.length() - System.lineSeparator().length());
    Files.writeString(log, withoutSeparator);

    BeaconLedger reopened = new FileBeaconLedger(dir);
    reopened.record(
        secondBeacon.kind(), BeaconLedger.beaconKey(secondBeacon), TickOutcome.ERROR, 1);

    // The real assertion: a SECOND reopen must see both records and must not throw.
    BeaconLedger reopenedAgain = new FileBeaconLedger(dir);
    assertTrue(
        reopenedAgain.handled(firstBeacon.kind(), BeaconLedger.beaconKey(firstBeacon)),
        "the first (terminal, SIGNED) record must survive a torn-separator reopen+append+reopen");
    assertEquals(
        1,
        reopenedAgain.attempts(secondBeacon.kind(), BeaconLedger.beaconKey(secondBeacon)),
        "the second record, appended after the torn-separator reopen, must also survive");
  }
}
