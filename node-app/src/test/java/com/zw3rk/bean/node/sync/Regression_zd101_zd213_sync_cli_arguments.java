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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/** ZD101 / ZD213: the from-genesis CLI refuses non-positive sizes and parses --peers soundly. */
final class Regression_zd101_zd213_sync_cli_arguments {

  @Test
  void aNonPositiveUnitIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> FromGenesisSyncMain.Options.parse(new String[] {"--unit", "0"}));
    assertThrows(
        IllegalArgumentException.class,
        () -> FromGenesisSyncMain.Options.parse(new String[] {"--unit", "-5"}));
  }

  @Test
  void aNonPositiveFetchConnectionCountIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () -> FromGenesisSyncMain.Options.parse(new String[] {"--fetch-conns", "0"}));
  }

  @Test
  void positiveSizesAreAccepted() {
    FromGenesisSyncMain.Options o =
        FromGenesisSyncMain.Options.parse(new String[] {"--unit", "50", "--fetch-conns", "2"});
    assertEquals(50, o.unit());
    assertEquals(2, o.fetchConns());
  }

  @Test
  void aTrailingCommaAndABracketedIpv6LiteralParse() {
    List<FromGenesisSync.Peer> peers =
        FromGenesisSyncMain.parsePeerList("a.example:3001, [::1]:3002,");
    assertEquals(
        List.of(new FromGenesisSync.Peer("a.example", 3001), new FromGenesisSync.Peer("::1", 3002)),
        peers);
  }

  @Test
  void anEntryWithoutAPortIsRefusedByName() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> FromGenesisSyncMain.parsePeerList("a.example"));
    assertEquals("--peers: not a host:port entry: a.example", e.getMessage());
  }
}
