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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.AuthoritativeVerdictCsv.Verdict;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** TDD for {@link AuthoritativeVerdictCsv} — the render / parse round-trip + idempotency keying. */
final class AuthoritativeVerdictCsvTest {

  private static final String H1 =
      "aaaa000000000000000000000000000000000000000000000000000000000001";
  private static final String H2 =
      "bbbb000000000000000000000000000000000000000000000000000000000002";

  @Test
  void rendersHeaderAndOneRowPerVerdict() {
    String csv =
        AuthoritativeVerdictCsv.render(
            List.of(
                new Verdict(5000L, H1, AdoptionStatus.ADOPTED, "2026-07-06T00:00:00Z"),
                new Verdict(5001L, H2, AdoptionStatus.ORPHANED, "2026-07-06T00:00:00Z")));
    List<String> lines = csv.lines().toList();
    assertEquals("block_no,hash,status,checked_at", lines.get(0));
    assertEquals("5000," + H1 + ",ADOPTED,2026-07-06T00:00:00Z", lines.get(1));
    assertEquals("5001," + H2 + ",ORPHANED,2026-07-06T00:00:00Z", lines.get(2));
  }

  @Test
  void roundTripsThroughParseByHash() {
    List<Verdict> verdicts =
        List.of(
            new Verdict(5000L, H1, AdoptionStatus.ADOPTED, "2026-07-06T00:00:00Z"),
            new Verdict(5001L, H2, AdoptionStatus.UNKNOWN, "")); // pending, blank checked_at
    Map<String, Verdict> back =
        AuthoritativeVerdictCsv.parseByHash(
            AuthoritativeVerdictCsv.render(verdicts).lines().toList());
    assertEquals(2, back.size());
    assertEquals(AdoptionStatus.ADOPTED, back.get(H1).status());
    assertEquals(AdoptionStatus.UNKNOWN, back.get(H2).status());
    assertEquals("", back.get(H2).checkedAt());
    assertEquals(5000L, back.get(H1).blockNo());
  }

  @Test
  void keysByNormalizedLowercaseHash() {
    // A prior CSV written with an uppercase / 0x-prefixed hash must still be found by the lowercase
    // metrics hash — so idempotency does not break on a case difference.
    Map<String, Verdict> back =
        AuthoritativeVerdictCsv.parseByHash(
            List.of(
                "block_no,hash,status,checked_at",
                "5000,0x"
                    + H1.toUpperCase(java.util.Locale.ROOT)
                    + ",ADOPTED,2026-07-06T00:00:00Z"));
    assertTrue(back.containsKey(H1), "lookup by lowercase bare hex must hit the uppercase 0x row");
    assertEquals(AdoptionStatus.ADOPTED, back.get(H1).status());
  }

  @Test
  void skipsBlankAndMalformedRows() {
    Map<String, Verdict> back =
        AuthoritativeVerdictCsv.parseByHash(
            List.of(
                "block_no,hash,status,checked_at",
                "", // blank
                "5000," + H1 + ",ADOPTED,2026-07-06T00:00:00Z",
                "notanumber," + H2 + ",ADOPTED,ts", // bad block_no → skip
                "5002,,ADOPTED,ts")); // blank hash → skip
    assertEquals(1, back.size());
    assertTrue(back.containsKey(H1));
    assertFalse(back.containsKey(H2));
  }

  @Test
  void absentColumnsAndEmptyInputAreEmpty() {
    assertTrue(AuthoritativeVerdictCsv.parseByHash(List.of()).isEmpty());
    assertTrue(
        AuthoritativeVerdictCsv.parseByHash(List.of("block_no,hash,status,checked_at")).isEmpty());
  }
}
