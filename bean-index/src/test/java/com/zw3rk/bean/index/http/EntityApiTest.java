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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Rich entity API: cross-linked address/tx/asset/policy/output entities (ADR-0011; rules 4/8). */
final class EntityApiTest {

  private static final HexFormat HEX = HexFormat.of();
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");
  private EntityApi api;

  @BeforeEach
  void setUp() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.adaOut(addrA, 1_000_000L),
                            Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))),
                        Fixtures.oneAsset(bean, 7))))));
    index.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x20,
                        List.of(Fixtures.input(0x10, 0)),
                        List.of(Fixtures.adaOut(addrA, 900_000L)))))));
    api = new EntityApi(index);
  }

  @Test
  void addressEntity() {
    String json = api.address(addrA);
    assertTrue(json.contains("\"coins\":900000"), "only unspent balance");
    assertTrue(json.contains("\"utxo_count\":1"));
    assertTrue(json.contains("\"transaction_count\":2"), "creating tx10 + creating/spending tx20");
    assertTrue(json.contains(HEX.formatHex(Fixtures.txId(0x10))));
    assertTrue(json.contains(HEX.formatHex(Fixtures.txId(0x20))));
    assertTrue(
        json.contains("\"stake_address\":\"stake_test1"), "base address has a stake address");
  }

  @Test
  void transactionEntity() {
    String json = api.transaction(Fixtures.txId(0x20)).orElseThrow();
    assertTrue(json.contains("\"slot_no\":200"));
    assertTrue(json.contains("\"block_no\":2"));
    assertTrue(json.contains("\"output_count\":1"));
    assertTrue(json.contains("\"input_count\":1"));
    assertTrue(json.contains("0@" + HEX.formatHex(Fixtures.txId(0x10))), "consumed input ref");
  }

  @Test
  void unknownTransactionAbsent() {
    org.junit.jupiter.api.Assertions.assertTrue(api.transaction(Fixtures.txId(0x99)).isEmpty());
  }

  @Test
  void assetEntity() {
    String json = api.asset(bean);
    assertTrue(json.contains("\"fingerprint\":\"" + AssetFingerprint.of(bean) + "\""));
    assertTrue(json.contains("\"total_supply\":7"));
    assertTrue(json.contains("\"holder_count\":1"));
    assertTrue(json.contains("\"first_mint_slot\":100"));
    assertTrue(json.contains(HEX.formatHex(addrB)), "holder by address hex");
  }

  @Test
  void policyEntity() {
    String json = api.policy(bean.policyId());
    assertTrue(json.contains("\"asset_count\":1"));
    assertTrue(json.contains(AssetFingerprint.of(bean)));
  }

  @Test
  void outputEntity() {
    String json = api.output(new OutputRef(Fixtures.txId(0x10), 1)).orElseThrow();
    assertTrue(json.contains(CardanoAddress.toBech32(addrB)));
    assertTrue(json.contains(HEX.formatHex(bean.policyId())));
  }

  @Test
  void handleAtResolvesHistorically() {
    AssetId handle = new AssetId(AdaHandle.mainnetPolicy(), AdaHandle.classicAssetName("cardano"));
    HandleIndex handles = new HandleIndex();
    handles.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.txMint(
                        0x30,
                        List.of(),
                        List.of(Fixtures.assetOut(addrA, 2_000_000L, Fixtures.oneAsset(handle, 1))),
                        Fixtures.oneAsset(handle, 1))))));
    handles.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x31,
                        List.of(Fixtures.input(0x30, 0)),
                        List.of(
                            Fixtures.assetOut(
                                addrB, 2_000_000L, Fixtures.oneAsset(handle, 1))))))));

    EntityApi withHandles = new EntityApi(new InMemoryIndex(), handles);
    String at150 = withHandles.handleAt("$cardano", 150).orElseThrow();
    assertTrue(at150.contains(CardanoAddress.toBech32(addrA)), "A held $cardano at slot 150");
    assertTrue(at150.contains("\"at_slot\":150"));
    String at250 = withHandles.handleAt("cardano", 250).orElseThrow();
    assertTrue(at250.contains(CardanoAddress.toBech32(addrB)), "B held it at slot 250");

    assertTrue(
        new EntityApi(new InMemoryIndex()).handleAt("cardano", 150).isEmpty(),
        "no historical index wired ⇒ empty");
  }
}
