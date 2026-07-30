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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class AccountingGenesisContextTest {

  @TempDir Path temporary;

  @Test
  void noGenesisDocumentsMeansAccountingIsHonestlyUnavailable() throws Exception {
    assertTrue(AccountingGenesisContext.load(Map.of(), "preview", 2160).isEmpty());
  }

  @Test
  void partialGenesisSetFailsClosedAndNamesEveryMissingInput() throws Exception {
    Path byron = write("byron.json", "{\"protocolConsts\":{\"protocolMagic\":2}}");
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                AccountingGenesisContext.load(
                    Map.of("--byron-genesis", byron.toString()), "preview", 2160));
    assertTrue(failure.getMessage().contains("--shelley-genesis"));
    assertTrue(failure.getMessage().contains("--alonzo-genesis"));
    assertTrue(failure.getMessage().contains("--conway-genesis"));
  }

  @Test
  void completeUniformNetworkInputsBindIdentityRewardScheduleAndClock() throws Exception {
    AccountingGenesisContext context = load("preview", 2L, 86_400L);
    assertEquals(2L, context.identity().networkMagic());
    assertEquals(0, context.identity().networkId());
    assertEquals(45_000_000_000_000_000L, context.configuration().maxLovelaceSupply());
    assertEquals(20L, context.configuration().slotCoefficientInverse());
    assertEquals(86_400L, context.configuration().epochLength());
    assertEquals(86_400L, context.genesis().epochSchedule().afterEpochSlots());
    assertEquals(
        Instant.parse("2022-10-25T00:00:00Z").plusSeconds(86_400L),
        context.epochTime().startOf(1L));
  }

  @Test
  void mainnetUsesTheByronPrefixForEpochAndWallClock() throws Exception {
    AccountingGenesisContext context = load("mainnet", 764_824_073L, 432_000L);
    assertEquals(1, context.identity().networkId());
    assertEquals(208L, context.genesis().epochSchedule().transitionEpoch());
    assertEquals(4_492_800L, context.genesis().epochSchedule().transitionSlot());
    assertEquals(
        Instant.parse("2017-09-23T21:44:51Z").plusSeconds(4_492_800L * 20L),
        context.epochTime().startOf(208L));
  }

  private AccountingGenesisContext load(String network, long magic, long epochLength)
      throws Exception {
    Map<String, String> options = new HashMap<>();
    options.put(
        "--byron-genesis",
        write(
                "byron-" + network + ".json",
                "{\"protocolConsts\":{\"protocolMagic\":" + magic + "}}")
            .toString());
    options.put(
        "--shelley-genesis",
        write(
                "shelley-" + network + ".json",
                """
                {
                  "systemStart": "%s",
                  "slotLength": 1,
                  "activeSlotsCoeff": 0.05,
                  "epochLength": %d,
                  "maxLovelaceSupply": 45000000000000000
                }
                """
                    .formatted(
                        "mainnet".equals(network) ? "2017-09-23T21:44:51Z" : "2022-10-25T00:00:00Z",
                        epochLength))
            .toString());
    options.put("--alonzo-genesis", write("alonzo-" + network + ".json", "{}").toString());
    options.put("--conway-genesis", write("conway-" + network + ".json", "{}").toString());
    return AccountingGenesisContext.load(options, network, 2160).orElseThrow();
  }

  private Path write(String name, String contents) throws Exception {
    Path path = temporary.resolve(name);
    Files.writeString(path, contents);
    return path;
  }
}
