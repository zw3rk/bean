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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS80: {@link SnapshotGovStateLoader#loadPulserGovActionStatesRaw} reads the DRep pulser's
 * proposals ({@code ConwayGovState[6] = [PulsingSnapshot, RatifyState]}, {@code PulsingSnapshot =
 * [psProposals, …]}, cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/DRepPulser.hs:99-151}), not the live
 * proposals of index 0. On the four real snapshots of the WS80 scan it returns what the pulser
 * holds ({@code logs/ws80-pulser-diff.log}).
 */
class SnapshotGovStateLoaderPulserTest {

  private static final HexFormat HEX = HexFormat.of();

  private static String gas(int txByte, String votes) {
    return "87825820"
        + String.format("%02x", txByte).repeat(32)
        + "00a0"
        + votes
        + "a0"
        + "f6"
        + "00"
        + "01";
  }

  @Test
  void thePulsersProposalsAreReadInOrder() {
    String live = gas(0x11, "a1" + "8200581c" + "33".repeat(28) + "01");
    String pulserB = gas(0x22, "a0");
    String pulserA = gas(0x11, "a0");
    String govState =
        "87"
            + "82"
            + "80"
            + "81"
            + live // proposals = [roots, omap]: the live GovActionStates
            + "f6" // committee
            + "f6" // constitution
            + "80"
            + "80"
            + "80" // cur / prev / future pparams (shapes not read)
            + "82" // dRepPulsingState = [PulsingSnapshot, RatifyState]
            + "84"
            + "82"
            + pulserB
            + pulserA
            + "a0"
            + "a0"
            + "a0" // [psProposals, …]
            + "80"; // RatifyState
    Map<GovActionId, byte[]> pulser =
        SnapshotGovStateLoader.loadPulserGovActionStatesRaw(HEX.parseHex(govState));
    assertEquals(
        List.of(pulserB, pulserA),
        pulser.values().stream().map(HEX::formatHex).toList(),
        "psProposals in the pulser's order, with the pulser's (empty) votes");
    assertEquals(
        List.of(
            new GovActionId(HEX.parseHex("22".repeat(32)), 0),
            new GovActionId(HEX.parseHex("11".repeat(32)), 0)),
        List.copyOf(pulser.keySet()));
  }
}
