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
package com.zw3rk.bean.index.utxorpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.Pattern;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/** UtxoRPC query/sync semantics over the index (ADR-0011; rules 4/8). */
final class UtxoRpcServiceTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final AssetId bean = Fixtures.asset(0x0A, "BEAN");
  private final byte[] witnessDatum = {0x01};

  private UtxoRpcService service() {
    InMemoryIndex index = new InMemoryIndex();
    WitnessSet wits =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(witnessDatum),
            List.of());
    var tx =
        Fixtures.tx(
            0x10,
            List.of(),
            List.of(
                Fixtures.adaOut(addrA, 1_000_000L),
                Fixtures.assetOut(addrB, 2_000_000L, Fixtures.oneAsset(bean, 7))));
    index.apply(
        new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of(Fixtures.btx(tx, wits, null, true))));
    return new UtxoRpcService(index);
  }

  @Test
  void readUtxosByRef() {
    assertEquals(1, service().readUtxos(List.of(new U5cTxoRef(Fixtures.txId(0x10), 0))).size());
    assertTrue(service().readUtxos(List.of(new U5cTxoRef(Fixtures.txId(0x99), 0))).isEmpty());
  }

  @Test
  void searchUtxosByPredicate() {
    UtxoRpcService svc = service();
    assertEquals(1, svc.searchUtxos(new Pattern.Address(addrA)).size());
    assertEquals(1, svc.searchUtxos(new Pattern.Asset(bean.policyId(), bean.assetName())).size());
    assertEquals(1, svc.searchUtxos(new Pattern.Asset(bean.policyId(), null)).size());
  }

  @Test
  void searchUtxosRejectsWildcardUnlessExplicitlyAllowed() {
    UtxoRpcService svc = service();
    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> svc.searchUtxos(Pattern.any()));
    assertTrue(ex.getMessage().contains("allowFullScan=true"), ex.getMessage());
    assertEquals(2, svc.searchUtxos(Pattern.any(), true).size());
  }

  @Test
  void readDataAndTip() {
    UtxoRpcService svc = service();
    assertTrue(svc.readData(Blake2b.hash256(witnessDatum)).isPresent());
    assertTrue(svc.readData(Fixtures.hash32(0xEE)).isEmpty());
    assertEquals(100L, svc.readTip().orElseThrow().slot());
  }
}
