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
package com.zw3rk.bean.ledger.conway.ndc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ndc.FixtureStateBuilder.Built;
import com.zw3rk.bean.testkit.ledgerrules.FixtureLoader;
import com.zw3rk.bean.testkit.ledgerrules.FixtureRoot;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Loads the pinned pragma ledger-rules corpus from the NDC cache ({@code make ndc-fetch}) and
 * checks the loader and the stage-1 builder against it. Excluded from {@code test}; run by {@code
 * :ledger-conway:ndcLedgerReport} (or with {@code --tests}). Nothing from the corpus is copied into
 * the repository: the counts below are measurements of the pinned checkout.
 */
@Tag("ndc")
@Tag("ndc-ledger")
final class NdcLedgerFixtureLoadSmokeTest {

  private static final int FIXTURES = 368;

  private static List<LedgerFixture> loaded;

  private static synchronized List<LedgerFixture> all() {
    if (loaded == null) {
      loaded = FixtureLoader.loadAll(FixtureRoot.fromSystemProperties());
    }
    return loaded;
  }

  @Test
  void loadsAll368FixturesWithEveryRefResolved() throws IOException {
    Path root = FixtureRoot.fromSystemProperties();
    List<LedgerFixture> fixtures = all();
    assertEquals(FIXTURES, fixtures.size());
    // Ids are five-digit and strictly increasing; the pinned corpus runs 00001..00382 with gaps.
    assertEquals("00001", fixtures.get(0).id());
    assertEquals("00382", fixtures.get(fixtures.size() - 1).id());
    for (int i = 1; i < fixtures.size(); i++) {
      assertTrue(fixtures.get(i - 1).id().compareTo(fixtures.get(i).id()) < 0);
    }
    // Independent of the loader: the number of "$ref" keys in the raw files must equal the number
    // of resolved references. A reference the loader skipped would show up here.
    long rawRefs = 0;
    for (Path f : FixtureRoot.scenarioFiles(root)) {
      String text = Files.readString(f, StandardCharsets.UTF_8);
      rawRefs += text.split("\"\\$ref\"", -1).length - 1;
    }
    long resolved =
        fixtures.stream()
            .mapToLong(f -> (f.eraHistoryRef() != null ? 1 : 0) + (f.paramsRef() != null ? 1 : 0))
            .sum();
    assertEquals(rawRefs, resolved);
    assertTrue(resolved > 0);
    for (LedgerFixture f : fixtures) {
      assertNotNull(f.params());
      assertNotNull(f.eraHistory());
      assertTrue(f.transaction().length > 0, f.id());
    }
  }

  @Test
  void expectedOutcomeAndStateCountsMatchTheSurvey() {
    List<LedgerFixture> fixtures = all();
    long pass = fixtures.stream().filter(f -> f.expected() instanceof LedgerFixture.Pass).count();
    long decode =
        fixtures.stream()
            .filter(f -> f.expected() instanceof LedgerFixture.DecodingFailure)
            .count();
    long fail = fixtures.stream().filter(f -> f.expected() instanceof LedgerFixture.Fail).count();
    assertEquals(126, pass);
    assertEquals(5, decode);
    assertEquals(237, fail);
    assertEquals(
        76, fixtures.stream().filter(f -> !f.initialState().committee().isEmpty()).count());
    assertEquals(
        67, fixtures.stream().filter(f -> !f.initialState().proposals().isEmpty()).count());
    assertEquals(5, fixtures.stream().filter(f -> !f.initialState().roots().isEmpty()).count());
    assertEquals(41, fixtures.stream().filter(f -> f.initialState().guardrail() != null).count());
    assertEquals(
        4,
        fixtures.stream()
            .filter(f -> f.initialState().treasury() + f.initialState().reserves() > 0)
            .count());
  }

  @Test
  void stageOneBuilderAcceptsEveryFixture() {
    Map<Long, Integer> majors = new TreeMap<>();
    for (LedgerFixture f : all()) {
      Built b = FixtureStateBuilder.build(f);
      majors.merge((long) b.protocolMajor(), 1, Integer::sum);
      long slot = f.point().slot();
      assertEquals(0, b.networkId(), f.id());
      assertTrue(b.horizon().endSlot() > slot, f.id());
      assertEquals((slot / 432_000L + 1) * 432_000L, b.horizon().endSlot(), f.id());
      assertEquals(slot / 432_000L, b.epochOfSlot().applyAsLong(slot), f.id());
    }
    System.out.println(
        "ndc-ledger stage 1: built "
            + all().size()
            + " fixtures; protocol majors "
            + majors.entrySet().stream()
                .map(e -> e.getKey() + "x" + e.getValue())
                .collect(Collectors.joining(",")));
  }
}
