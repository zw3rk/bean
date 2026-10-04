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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** S2c: a corrupt ledger file is quarantined and the ledger starts empty (never fails boot). */
final class FileBeaconLedgerQuarantineTest {

  @TempDir Path tmp;

  private static final SignedEntityKind CTX = SignedEntityKind.CARDANO_TRANSACTIONS;

  private static String line(long epoch) {
    String key = BeaconLedger.beaconKey(new Beacon.CardanoTransactions(epoch, 1));
    return CTX.wireTag()
        + " SIGNED 1 "
        + Base64.getEncoder().encodeToString(key.getBytes(StandardCharsets.UTF_8));
  }

  private static List<Path> quarantined(Path dir) throws IOException {
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(p -> p.getFileName().toString().startsWith("entries.log.corrupt-")).toList();
    }
  }

  @Test
  void aCorruptLineInTheMiddleQuarantinesTheFileAndStartsEmpty() throws IOException {
    Path dir = tmp.resolve("ledger");
    Files.createDirectories(dir);
    Files.write(
        dir.resolve("entries.log"),
        (line(1) + "\nthis is not a record\n" + line(2) + "\n").getBytes(StandardCharsets.UTF_8));

    FileBeaconLedger ledger = new FileBeaconLedger(dir);

    assertEquals(1, quarantined(dir).size());
    assertFalse(ledger.handled(CTX, BeaconLedger.beaconKey(new Beacon.CardanoTransactions(1, 1))));
    String key = BeaconLedger.beaconKey(new Beacon.CardanoTransactions(3, 1));
    ledger.record(CTX, key, TickOutcome.SIGNED, 1);
    assertTrue(new FileBeaconLedger(dir).handled(CTX, key), "the fresh ledger persists normally");
  }

  @Test
  void invalidUtf8AlsoQuarantines() throws IOException {
    Path dir = tmp.resolve("ledger2");
    Files.createDirectories(dir);
    Files.write(dir.resolve("entries.log"), new byte[] {(byte) 0xC3, (byte) 0x28, '\n'});

    new FileBeaconLedger(dir);

    assertEquals(1, quarantined(dir).size());
  }

  @Test
  void aHealthyFileIsNeverQuarantined() throws IOException {
    Path dir = tmp.resolve("ledger3");
    Files.createDirectories(dir);
    Files.write(dir.resolve("entries.log"), (line(1) + "\n").getBytes(StandardCharsets.UTF_8));

    FileBeaconLedger ledger = new FileBeaconLedger(dir);

    assertEquals(0, quarantined(dir).size());
    assertTrue(ledger.handled(CTX, BeaconLedger.beaconKey(new Beacon.CardanoTransactions(1, 1))));
  }
}
