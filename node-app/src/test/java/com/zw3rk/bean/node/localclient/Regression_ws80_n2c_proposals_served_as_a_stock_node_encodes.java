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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;

/**
 * WS80 (owner decision 2026-10-01, option C): {@code GetProposals} serves a proposal tabled by a
 * followed block the way a stock node encodes it. Bean holds the transaction's {@code
 * proposal_procedure} bytes (normalized where a record was framed header-first, WS75); a stock node
 * answers {@code EncCBOR} of the decoded {@code GovActionState} (ouroboros-consensus {@code
 * 0ce94ef21} {@code Shelley/Ledger/Query.hs:1035}; cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:336-346}, {@code :574-581},
 * {@code :979-997}). The real vectors are mainnet proposal procedures (the WS80 scan): already in
 * the stock form, they must be served unchanged.
 */
class Regression_ws80_n2c_proposals_served_as_a_stock_node_encodes {

  private static final HexFormat HEX = HexFormat.of();
  private static final String TX_ID = "ab".repeat(32);

  /** The {@code GovActionState} bean serves for {@code procedure}, no votes, epochs 600/606. */
  private static String served(String procedure) {
    return HEX.formatHex(
        StakingQueryCodec.encodeGovActionState(
            new StakingQueryCodec.GovActionStateView(
                new GovActionId(HEX.parseHex(TX_ID), 0),
                new LinkedHashMap<>(),
                new LinkedHashMap<>(),
                new LinkedHashMap<>(),
                HEX.parseHex(procedure),
                600,
                606)));
  }

  /** The stock {@code GovActionState} around a stock-encoded {@code procedure}. */
  private static String stock(String procedure) {
    return "87" + "825820" + TX_ID + "00" + "a0a0a0" + procedure + "190258" + "19025e";
  }

  /** Mainnet chunk 6791, block 260, tx 21: a NewConstitution proposal, already stock-encoded. */
  private static final String NEW_CONSTITUTION =
      "841b000000174876e800581de111ce01cd0e4dbba24d7f99d3516ae9229f0199ed4b9315fe4693b64b8305f6828"
          + "27842697066733a2f2f6261666b726569617a686861776537736a777574686366676c336d6d7632737765"
          + "633773756b76636c75336f6c69377164797a3475686875766d7958202a61e2f4b63442978140c77a70da"
          + "ab3961b22b12b63b13949a390c097214d1c5581cfa24fb305126805cf2164c161d852a0e7330cf988f1f"
          + "e558cf7d4a64827842697066733a2f2f6261666b726569656863656b6868737133346363657a776e3436"
          + "6272673365756a36746273346734796a6b61763334756b7176626e7a61796132615820d085e5af96521a"
          + "e2670400e76c3a1e4b4eb902139ddaa83bde7580e7e9d7ddec";

  /** Mainnet chunk 8975, block 259, tx 5: a ParameterChange (keys 16, 20, 21). */
  private static final String PARAMETER_CHANGE =
      "841b000000174876e800581de1192688a334130db2b51aedea594301010b0d1d2e9a86a460932520ba84008258"
          + "20c75bb221606687aa858ec89c7a15c88e9c17054f2e045ae31ecc8a9687cd206e00a3101a047868c01482"
          + "1a010b07601b00000002540be40015821a049e8e601b00000004a817c800581cfa24fb305126805cf216"
          + "4c161d852a0e7330cf988f1fe558cf7d4a64827842697066733a2f2f6261666b7265696663356374356670"
          + "657534796778366b3463717a62797a6e793778666d756c6a7977676e376a6765337a6b66327469646163"
          + "796d5820f200d39e39a3db74bdaa4f04865b4da38b5403322984c6fdcaf09bd44cacf868";

  @Test
  void realMainnetProposalsAreServedUnchanged() {
    assertEquals(stock(NEW_CONSTITUTION), served(NEW_CONSTITUTION));
    assertEquals(stock(PARAMETER_CHANGE), served(PARAMETER_CHANGE));
  }

  private static final String HEAD = "841a000f4240581de1" + "11".repeat(28);
  private static final String ANCHOR = "8268" + "68747470733a2f2f" + "5820" + "22".repeat(32);

  /**
   * An anchor framed header-first ({@code 9f ff url hash}, valid below decoder version 12) is held
   * normalized ({@code 98 02}); the stock node re-encodes the decoded {@code Anchor} as {@code
   * [url, hash]} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:1013-1018}).
   */
  @Test
  void aHeaderFirstAnchorIsServedDefinite() {
    String heldAnchor = "9802" + ANCHOR.substring(2);
    assertEquals(stock(HEAD + "8106" + ANCHOR), served(HEAD + "8106" + heldAnchor));
  }

  /**
   * A cost model is a Haskell list, and {@code encodeList} writes more than 23 elements indefinite
   * ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:470-471}; {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:499-508}); the update
   * map comes back in field order ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/
   * PParams.hs:248-259}).
   */
  @Test
  void aCostModelChangeIsServedWithAnIndefiniteListInFieldOrder() {
    String costs = "00".repeat(25);
    String held = HEAD + "8400f6" + "a2" + "12a102" + "9819" + costs + "00182c" + "f6" + ANCHOR;
    String stock =
        HEAD + "8400f6" + "a2" + "00182c" + "12a102" + "9f" + costs + "ff" + "f6" + ANCHOR;
    assertEquals(stock(stock), served(held));
  }

  /**
   * Treasury withdrawals are a {@code Map AccountAddress Coin}: by network, then the credential
   * with {@code ScriptHashObj} before {@code KeyHashObj} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:183-191}; {@code Credential.hs:98-101}),
   * so a script account ({@code f1…}) precedes a key account ({@code e1…}) though its bytes sort
   * after.
   */
  @Test
  void treasuryWithdrawalsAreServedInAccountAddressOrder() {
    String key = "581de1" + "33".repeat(28);
    String script = "581df1" + "44".repeat(28);
    String held = HEAD + "8302" + "a2" + key + "01" + script + "02" + "f6" + ANCHOR;
    String stock = HEAD + "8302" + "a2" + script + "02" + key + "01" + "f6" + ANCHOR;
    assertEquals(stock(stock), served(held));
  }

  /**
   * UpdateCommittee: the removed members are a {@code Set} (tag 258 from version 9, {@code
   * Encoder.hs:479-490}), the quorum a unit interval re-encoded from the reduced fraction ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-178}).
   */
  @Test
  void anUpdateCommitteeIsServedWithTheSetTagAndAReducedQuorum() {
    String member = "8200581c" + "55".repeat(28);
    String held = HEAD + "8504f6" + "81" + member + "a0" + "d81e820204" + ANCHOR;
    String stock = HEAD + "8504f6" + "d9010281" + member + "a0" + "d81e820102" + ANCHOR;
    assertEquals(stock(stock), served(held));
  }
}
