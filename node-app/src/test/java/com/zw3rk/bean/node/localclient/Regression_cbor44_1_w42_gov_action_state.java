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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * CBOR44-1 (node-app half): under W42 {@code GetProposals} serves a parameter-update proposal
 * carrying the Leios tags 49-56 instead of throwing on the hardcoded {@code PPARAMS_UPDATE} (tags
 * {@code 0..48}).
 *
 * <p>(-) cases fail before the fix and pass after; (+) cases hold on both.
 */
final class Regression_cbor44_1_w42_gov_action_state {

  private static final HexFormat HEX = HexFormat.of();
  private static final String TX_ID = "ab".repeat(32);

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code [deposit, reward_account, [0, nil, update, nil], [url, hash]]}. */
  private static byte[] procedure(byte[] ppUpdate) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(1_000_000L)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeNull()
        .writeEncoded(ppUpdate)
        .writeNull()
        .writeArrayHeader(2)
        .writeText("https://example.com")
        .writeBytes(filled(32, 0x02))
        .toByteArray();
  }

  private static String served(byte[] proc) {
    return HEX.formatHex(
        StakingQueryCodec.encodeGovActionState(
            new StakingQueryCodec.GovActionStateView(
                new GovActionId(HEX.parseHex(TX_ID), 0),
                new LinkedHashMap<>(),
                new LinkedHashMap<>(),
                new LinkedHashMap<>(),
                proc,
                600,
                606)));
  }

  /** The stock {@code GovActionState} around a stock-encoded {@code procedure}. */
  private static String stock(String procedure) {
    return "87" + "825820" + TX_ID + "00" + "a0a0a0" + procedure + "190258" + "19025e";
  }

  /** (-) A proposal carrying tag 49 is served under W42, canonically re-encoded. */
  @Test
  void w42ProposalWithLeiosTagServed() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    // {49: 100} with the value in 8-byte width: served in the canonical spelling.
    byte[] held = procedure(HEX.parseHex("a118311b0000000000000064"));
    byte[] canonical = procedure(HEX.parseHex("a118311864"));
    assertEquals(stock(HEX.formatHex(canonical)), assertDoesNotThrow(() -> served(held)));
  }

  /** (+) A tag-48 proposal is served unchanged with no generation armed. */
  @Test
  void tag48ProposalServedUnarmed() {
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(48).writeUInt(7).toByteArray();
    byte[] canonical = procedure(update);
    assertEquals(stock(HEX.formatHex(canonical)), served(canonical));
  }
}
