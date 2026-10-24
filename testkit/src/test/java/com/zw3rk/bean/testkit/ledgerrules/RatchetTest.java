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
package com.zw3rk.bean.testkit.ledgerrules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The ratchet file: round trip, ordering, and a diff that names every changed id. */
class RatchetTest {

  @TempDir Path tmp;

  private static Map<String, String> sample() {
    Map<String, String> m = new TreeMap<>();
    m.put("00002", "Accepted");
    m.put("00001", "BadInputsUTxO");
    m.put("00003", "ValidationTagMismatch/PassedUnexpectedly");
    return m;
  }

  @Test
  void writesSortedTwoSpaceJsonWithFinalNewline() throws IOException {
    Path f = tmp.resolve("sub/r.json");
    Ratchet.write(f, sample());
    assertEquals(
        "{\n"
            + "  \"00001\": \"BadInputsUTxO\",\n"
            + "  \"00002\": \"Accepted\",\n"
            + "  \"00003\": \"ValidationTagMismatch/PassedUnexpectedly\"\n"
            + "}\n",
        Files.readString(f));
  }

  @Test
  void readReturnsWhatWasWritten() {
    Path f = tmp.resolve("r.json");
    Ratchet.write(f, sample());
    assertEquals(sample(), Ratchet.read(f));
    assertTrue(Ratchet.diff(Ratchet.read(f), sample()).isEmpty());
  }

  @Test
  void diffNamesChangedMissingAndExtraIdsInBothDirections() {
    Map<String, String> ratchet = sample();
    Map<String, String> observed = sample();
    observed.put("00001", "Accepted"); // changed
    observed.remove("00002"); // in the ratchet only
    observed.put("00004", "bean:text"); // in the run only
    List<String> d = Ratchet.diff(ratchet, observed);
    assertEquals(
        List.of(
            "00001: ratchet=BadInputsUTxO observed=Accepted",
            "00002: ratchet=Accepted observed=<absent>",
            "00004: ratchet=<absent> observed=bean:text"),
        d);
  }

  @Test
  void emptyRatchetAgainstEmptyRunIsEqual() {
    assertTrue(Ratchet.diff(Map.of(), Map.of()).isEmpty());
  }

  @Test
  void rejectsFilesThatAreNotAnObjectOfStrings() throws IOException {
    Path f = tmp.resolve("bad.json");
    Files.writeString(f, "[\"00001\"]");
    assertThrows(IllegalArgumentException.class, () -> Ratchet.read(f));
    Files.writeString(f, "{\"00001\": 5}");
    assertThrows(IllegalArgumentException.class, () -> Ratchet.read(f));
    Files.writeString(f, "{\"00001\": \"a\", \"00001\": \"b\"}");
    assertThrows(IllegalArgumentException.class, () -> Ratchet.read(f));
  }

  @Test
  void aMissingFileIsAnError() {
    assertThrows(IllegalStateException.class, () -> Ratchet.read(tmp.resolve("absent.json")));
  }
}
