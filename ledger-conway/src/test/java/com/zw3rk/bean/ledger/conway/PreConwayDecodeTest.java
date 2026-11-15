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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Era-aware transaction-body decoding (genesis-sync goal #3): pre-Conway eras (Shelley→Babbage)
 * used {@code decodeWord64}/{@code decodeSet}, so real blocks carry value/structure Conway's strict
 * decoder rejects — 0-quantity multi-asset entries, duplicate {@code set} elements, and the {@code
 * update} body field (key 6, removed in Conway). {@code decodeBody(body, preConway=true)} accepts
 * them (pruning/deduping/skipping); the default strict path still rejects, so bean never admits a
 * malformed <em>Conway</em> body. The synthetic bodies here mirror the three deltas found while
 * decoding all of mainnet across eras (3.26M transactions, 0 decode failures).
 */
final class PreConwayDecodeTest {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  // {0:[[h'00*32',0]], 1:[[h'00', [1000000, {h'11*28':{h'41':0}}]]], 2:100} — a 0-quantity asset.
  private static final String ZERO_ASSET_BODY =
      "a300 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 0001 81 82"
          + " 581d60" + "00".repeat(28) + " 82 1a000f4240 a1 581c 11111111111111111111111111111111111111111111111111111111"
          + " a1 4141 0002 1864";

  // {0:[input,input(same)], 1:[[h'00',1000000]], 2:100} — a duplicate input in the set.
  private static final String DUP_INPUT_BODY =
      "a3"
          + "00 82 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 581d60" + "00".repeat(28) + " 1a000f4240"
          + "02 1864";

  // {0:[input], 1:[[h'00',1000000]], 2:100, 6:[]} — the pre-Conway `update` field (key 6).
  private static final String UPDATE_KEY_BODY =
      "a4"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 581d60" + "00".repeat(28) + " 1a000f4240"
          + "02 1864"
          + "06 80";

  @Test
  void zeroQuantityAssetIsPrunedPreConwayButRejectedInConway() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(hex(ZERO_ASSET_BODY), false),
        "Conway rejects a 0-quantity output asset (positive_coin)");

    Transaction tx = ConwayTx.decodeBody(hex(ZERO_ASSET_BODY), true);
    assertEquals(1_000_000, tx.outputs().get(0).value().coin(), "the ada coin survives");
    assertTrue(
        tx.outputs().get(0).value().multiAsset().isEmpty(),
        "the 0-quantity asset is pruned away pre-Conway");
  }

  @Test
  void duplicateInputIsDedupedPreConwayButRejectedInConway() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(hex(DUP_INPUT_BODY), false),
        "Conway's decodeSetEnforceNoDuplicates rejects a duplicate input");

    Transaction tx = ConwayTx.decodeBody(hex(DUP_INPUT_BODY), true);
    assertEquals(
        1, tx.inputs().size(), "pre-Conway decodeSet collapses the duplicate to one input");
  }

  @Test
  void updateFieldKey6IsSkippedPreConwayButRejectedInConway() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(hex(UPDATE_KEY_BODY), false),
        "Conway has no body key 6 (update was removed)");

    Transaction tx = ConwayTx.decodeBody(hex(UPDATE_KEY_BODY), true);
    assertEquals(1, tx.inputs().size(), "the body still decodes; the update field is skipped");
    assertEquals(100, tx.fee(), "the fee after the skipped key is read correctly");
  }

  // {…, 4:[[6,[0,{}]]]} — a move_instantaneous_rewards (MIR) certificate (tag 6).
  private static final String MIR_CERT_BODY =
      "a4"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 581d60" + "00".repeat(28) + " 1a000f4240"
          + "02 1864"
          + "04 81 82 06 82 00 a0";

  // {…, 4:[[5,h28,h28,h32]]} — a genesis_key_delegation certificate (tag 5).
  private static final String GENESIS_DELEG_BODY =
      "a4"
          + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 581d60" + "00".repeat(28) + " 1a000f4240"
          + "02 1864"
          + "04 81 84 05 581c 11111111111111111111111111111111111111111111111111111111"
          + " 581c 22222222222222222222222222222222222222222222222222222222"
          + " 5820 0000000000000000000000000000000000000000000000000000000000000000";

  @Test
  void mirCertTag6IsAcceptedPreConwayButRejectedInConway() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(hex(MIR_CERT_BODY), false),
        "Conway removed certificate tag 6 (move_instantaneous_rewards)");

    Transaction tx = ConwayTx.decodeBody(hex(MIR_CERT_BODY), true);
    assertEquals(0, tx.certificates().keyRegistrations(), "MIR carries no stake deposit");
    assertEquals(0, tx.certificates().explicitDeposits(), "MIR contributes no tx deposit");
    assertEquals(100, tx.fee(), "the body decodes past the MIR certificate");
  }

  @Test
  void genesisKeyDelegationTag5IsAcceptedPreConwayButRejectedInConway() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(hex(GENESIS_DELEG_BODY), false),
        "Conway removed certificate tag 5 (genesis_key_delegation)");

    Transaction tx = ConwayTx.decodeBody(hex(GENESIS_DELEG_BODY), true);
    assertEquals(
        0, tx.certificates().explicitDeposits(), "genesis delegation contributes no deposit");
    assertEquals(100, tx.fee(), "the body decodes past the genesis-delegation certificate");
  }
}
