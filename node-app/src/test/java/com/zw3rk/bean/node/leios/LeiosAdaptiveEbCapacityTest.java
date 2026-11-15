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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.EbForge;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.node.forge.ForgeEbCapacityScale;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * w44 adaptive endorsements reach EVERY component of the EB capacity this producer forges under
 * ({@code scaleDijkstraEbMeasure}): transaction bytes, both execution-unit budgets, the
 * reference-script cap and the references capacity; and nothing changes without a scale.
 */
final class LeiosAdaptiveEbCapacityTest {

  private static final long SLOT = 500;

  @AfterEach
  void reset() {
    ForgeEbCapacityScale.install(null);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray();
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool mempool(int n) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int i = 1; i <= n; i++) {
      tip.put(new Transaction.Input(filled(32, i), 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (int i = 1; i <= n; i++) {
      mempool.add(Mempool.Tx.decode(standaloneTx(filled(32, i))));
    }
    return mempool;
  }

  private static LeiosProducerService service(Mempool mempool, LeiosParams params) {
    byte[] p0 = new byte[28];
    for (int i = 0; i < 28; i++) {
      p0[i] = (byte) (1 + i);
    }
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                params,
                mempool,
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    svc.setDemoWireGeneration(WireGeneration.W41); // the references bound is read from W41 on
    return svc;
  }

  private static LeiosParams params(long sizeEb, long sizeEbTx) {
    return new LeiosParams(1, 4, 40, 90_000, sizeEb, sizeEbTx, 1, 1, 3, 4);
  }

  @Test
  void everyCapacityComponentIsScaled() {
    LeiosProducerService svc = service(mempool(1), params(40_000, 260_000));
    svc.setEbExUnitsSources(e -> 720_000_000L, e -> 200_000_000_000L);
    svc.setEbRefScriptCapSource(e -> 1_048_576L);

    LeiosProducerService.EbParams full = svc.ebParamsAt(SLOT);
    assertEquals(260_000L, full.sizeEbTx());
    assertEquals(40_000L, full.sizeEb());
    assertEquals(720_000_000L, full.exMem());
    assertEquals(200_000_000_000L, full.exSteps());

    ForgeEbCapacityScale.install(() -> 0.5);
    LeiosProducerService.EbParams half = svc.ebParamsAt(SLOT);
    assertEquals(130_000L, half.sizeEbTx(), "maxEndorserBlockTxsSize");
    assertEquals(360_000_000L, half.exMem(), "maxEndorserBlockExUnits memory");
    assertEquals(100_000_000_000L, half.exSteps(), "maxEndorserBlockExUnits steps");
    assertEquals(
        19_997L,
        EbForge.w41ReferencesCapacity(half.sizeEb()),
        "leiosReferencesCapacity maxEndorserBlockReferencesSize: (40,000 − 5) / 2, floored");
    // Key 48 is read by the body build through the same scale (ProducerWiring wraps the source).
    assertEquals(
        524_288L,
        ForgeEbCapacityScale.scaled(svc::ebRefScriptCapAt).applyAsLong(SLOT),
        "maxRefScriptSizePerEndorserBlock");
    assertEquals(
        19_997L,
        ForgeEbCapacityScale.scaled(svc::ebReferencesCapacityAt).applyAsLong(SLOT),
        "the composition's references capacity agrees with the forge's");
    assertEquals(
        130_000L,
        ForgeEbCapacityScale.scaled(svc::sizeEbTxAt).applyAsLong(SLOT),
        "the size range's protocol ceiling agrees with the forge's");
  }

  @Test
  void anUngovernedBudgetStaysUnbounded() {
    LeiosProducerService svc = service(mempool(1), params(40_000, 260_000));
    ForgeEbCapacityScale.install(() -> 0.5);
    assertEquals(Long.MAX_VALUE, svc.ebParamsAt(SLOT).exMem());
    assertEquals(Long.MAX_VALUE, ForgeEbCapacityScale.scaled(svc::ebRefScriptCapAt).applyAsLong(1));
  }

  @Test
  void theForgedEbHoldsWhatTheScaledBytesAllow() {
    Mempool probe = mempool(4);
    long txSize = probe.snapshot().get(0).size();
    // Room for exactly four transactions at full scale, two at half.
    LeiosParams tight = params(40_000, 4 * txSize);

    Mempool m1 = mempool(4);
    LeiosProducerService full = service(m1, tight);
    full.reserveOverflowAnnouncement(SLOT, m1.snapshot()).orElseThrow();
    assertEquals(4, full.reservedTransactionCount(), "no scale: the protocol capacity");

    ForgeEbCapacityScale.install(() -> 0.5);
    Mempool m2 = mempool(4);
    LeiosProducerService half = service(m2, tight);
    half.reserveOverflowAnnouncement(SLOT, m2.snapshot()).orElseThrow();
    assertEquals(2, half.reservedTransactionCount(), "half the transaction bytes");
  }
}
