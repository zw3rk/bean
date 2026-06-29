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
package com.zw3rk.bean.index.dex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Executable inventory for durable SundaeSwap V3 fixtures and deliberately open gaps. */
final class SundaeSwapV3FixtureInventoryTest {

  private static final String INVENTORY = "/dex/sundae-v3/fixture-inventory.tsv";

  @Test
  void fixtureInventoryTracksPinnedResourcesAndKnownOpenGaps() {
    List<Row> rows = loadInventory();
    assertEquals(27, rows.size(), "new Sundae fixture work must update the inventory deliberately");

    Set<String> names = new HashSet<>();
    for (Row row : rows) {
      assertTrue(names.add(row.name()), "duplicate inventory row " + row.name());
      if ("pinned".equals(row.state())) {
        assertFalse(row.resource().equals("-"), row.name());
        assertResourceExists(row.resource(), row.name());
      } else {
        assertEquals("open", row.state(), row.name());
        assertEquals("-", row.resource(), row.name());
      }
    }

    Map<String, Long> pinnedByScope =
        rows.stream()
            .filter(row -> row.state().equals("pinned"))
            .collect(Collectors.groupingBy(Row::scope, Collectors.counting()));
    assertEquals(8L, pinnedByScope.get("pool_state"));
    assertEquals(3L, pinnedByScope.get("swap_order"));
    assertEquals(1L, pinnedByScope.get("non_swap_order:DEPOSIT"));
    assertEquals(1L, pinnedByScope.get("non_swap_order:WITHDRAWAL"));
    assertEquals(1L, pinnedByScope.get("non_swap_order:DONATION"));
    assertEquals(1L, pinnedByScope.get("non_swap_order:STRATEGY"));
    assertEquals(3L, pinnedByScope.get("swap_scoop"));
    assertEquals(2L, pinnedByScope.get("non_swap_pool_spend:DEPOSIT"));
    assertEquals(1L, pinnedByScope.get("non_swap_pool_spend:WITHDRAWAL"));
    assertEquals(1L, pinnedByScope.get("current_pool_order_spend"));
    assertEquals(1L, pinnedByScope.get("historical_gross_output_oracle"));
    assertFalse(pinnedByScope.containsKey("non_swap_order:RECORD"));

    Set<String> openNames =
        rows.stream()
            .filter(row -> row.state().equals("open"))
            .map(Row::name)
            .collect(Collectors.toSet());
    assertEquals(
        Set.of(
            "GAP_RECORD_ORDER",
            "GAP_REMAINING_NON_SWAP_POOL_SPENDS",
            "GAP_FULL_ORACLE_FEE_PAYOUT_BREAKDOWN",
            "GAP_ADDITIONAL_STAKE_VARIANTS"),
        openNames);
  }

  private static void assertResourceExists(String resource, String rowName) {
    if (resource.startsWith("/")) {
      try (InputStream in = SundaeSwapV3FixtureInventoryTest.class.getResourceAsStream(resource)) {
        assertNotNull(in, rowName + " classpath resource missing: " + resource);
      } catch (IOException e) {
        throw new IllegalStateException("failed to close " + resource, e);
      }
      return;
    }
    for (Path path : List.of(Path.of(resource), Path.of("..").resolve(resource))) {
      if (Files.exists(path)) {
        return;
      }
    }
    throw new AssertionError(rowName + " lode resource missing: " + resource);
  }

  private static List<Row> loadInventory() {
    try (InputStream in = SundaeSwapV3FixtureInventoryTest.class.getResourceAsStream(INVENTORY)) {
      assertNotNull(in, "missing inventory resource " + INVENTORY);
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
        String header = reader.readLine();
        assertEquals("area\tname\tresource\tstate\tscope\tnotes", header);
        return reader
            .lines()
            .filter(line -> !line.isBlank())
            .map(SundaeSwapV3FixtureInventoryTest::parse)
            .toList();
      }
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + INVENTORY, e);
    }
  }

  private static Row parse(String line) {
    String[] parts = line.split("\t", -1);
    assertEquals(6, parts.length, line);
    return new Row(parts[0], parts[1], parts[2], parts[3], parts[4]);
  }

  private record Row(String area, String name, String resource, String state, String scope) {}
}
