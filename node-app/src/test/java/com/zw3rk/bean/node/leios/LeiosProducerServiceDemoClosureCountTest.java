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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The 2026-07-17 EB-fetch RCA's instrumentation defect: the {@code 🌿 leios status} line's {@code
 * EBs … received} counter incremented ONLY in the CIP-wire sink ({@code sink().ebFetched}) — the
 * demo-wire path magic-164 actually runs (dedicated {@code LeiosEbFollower} connection → {@code
 * LeiosRelayStore.putTxs}) was never counted, so the line read {@code received=0} across every
 * boot while closures demonstrably flowed (votes cast, certs embedded, eb-txs.dat growing). The
 * false "fetch is dead" reading triggered a full RCA.
 *
 * <p>Contract pinned here: a demo-wire closure deposit ({@code putTxs}) counts into {@code
 * received} exactly once per announce slot; a body-only deposit ({@code putEb}) does not count; a
 * self-forged EB mirrored into the demo store ({@code announceOverflow}) does not count (it was
 * never "received"); and the composed observer still forwards to the external (#193 persist)
 * observer. Purely offline (real blst for committee key derivation; no network/node/snapshot).
 */
final class LeiosProducerServiceDemoClosureCountTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** A live producer service with one local committee pool and an empty mempool. */
  private static LeiosProducerService service(byte[] poolId) {
    Mempool mempool = new Mempool(Map.of(), null, -1, 1 << 20);
    return LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(poolId, 1000))),
                  LeiosTestStake.operators(List.of(poolId)),
                  List.of(poolId),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
        .orElseThrow();
  }

  /** Extract the {@code received=N} value from the first status segment ("EBs forged=.. received=N"). */
  private static long receivedCount(LeiosProducerService svc) {
    String status = svc.status();
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile("EBs forged=\\d+ received=(\\d+)").matcher(status);
    assertTrue(m.find(), "status line carries the EBs received counter: " + status);
    return Long.parseLong(m.group(1));
  }

  @Test
  void demoWireClosureDepositCountsIntoReceived() {
    LeiosProducerService svc = service(fill(28, 0xA1));
    LeiosRelayStore store = svc.enableDemoWire();
    assertEquals(0, receivedCount(svc), "nothing received yet");

    store.putTxs(new DemoPoint(4200, filled(32, 0x77)), List.of(fill(64, 0x01)));

    assertEquals(1, receivedCount(svc), "a demo-wire closure deposit is a received EB");
  }

  @Test
  void duplicateSlotDepositCountsOnce() {
    LeiosProducerService svc = service(fill(28, 0xA2));
    LeiosRelayStore store = svc.enableDemoWire();

    store.putTxs(new DemoPoint(4300, filled(32, 0x71)), List.of(fill(64, 0x01)));
    store.putTxs(new DemoPoint(4300, filled(32, 0x72)), List.of(fill(64, 0x02)));

    assertEquals(1, receivedCount(svc), "the counter dedups by announce slot");
  }

  @Test
  void bodyOnlyDepositDoesNotCount() {
    LeiosProducerService svc = service(fill(28, 0xA3));
    LeiosRelayStore store = svc.enableDemoWire();

    store.putEb(
        new DemoPoint(4400, filled(32, 0x73)),
        new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(filled(32, 0x11), 100))));

    assertEquals(0, receivedCount(svc), "an EB body without its closure is not received");
  }

  @Test
  void externalPersistObserverStillNotified() {
    LeiosProducerService svc = service(fill(28, 0xA4));
    LeiosRelayStore store = svc.enableDemoWire();
    List<long[]> observed = new ArrayList<>();
    List<byte[]> observedTxs = new ArrayList<>();
    // The FullNodeMain wiring order: enableDemoWire() first, then the #193 persist observer.
    svc.setEbTxObserver(
        (slot, ebHash, txs) -> {
          observed.add(new long[] {slot});
          observedTxs.addAll(txs);
        });

    byte[] tx = fill(64, 0x05);
    store.putTxs(new DemoPoint(4500, filled(32, 0x74)), List.of(tx));

    assertEquals(1, observed.size(), "the #193 persist observer still fires");
    assertEquals(4500, observed.get(0)[0]);
    assertArrayEquals(tx, observedTxs.get(0), "tx bodies pass through unchanged");
    assertEquals(1, receivedCount(svc), "counting and persistence compose");
  }

  @Test
  void cipWireFetchStillCountsExactlyOnce() {
    LeiosProducerService svc = service(fill(28, 0xA5));
    svc.enableDemoWire(); // demo enabled must not double-count the CIP path
    LeiosFollowSink sink = svc.sink();

    EndorserBlock eb =
        new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x11), 120)));
    sink.announced(new LeiosAnnounce.BlockAnnouncement(4600, eb.id(), 0));
    sink.ebFetched(eb, List.of(fill(48, 0x51)));

    assertEquals(1, receivedCount(svc), "a CIP-wire fetch counts exactly once");
  }

  // ---- self-forged mirror exclusion ------------------------------------------------------------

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

  @Test
  void selfForgedMirrorIsNotCountedAsReceived() {
    byte[] p0 = fill(28, 0xA6);
    byte[] input = filled(32, 0x0A);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(new Transaction.Input(input, 0), UtxoEntry.ofCoin(5000));
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.add(Mempool.Tx.decode(standaloneTx(input)));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();

    // Forge + mirror an EB from the mempool overflow: putTxs fires on the demo store, but this EB
    // was forged locally, not received from a peer.
    List<Mempool.Tx> overflow = mempool.snapshot();
    assertEquals(1, overflow.size());
    assertTrue(svc.announceOverflow(4700, overflow).isPresent(), "the EB is forged + announced");

    assertEquals(0, receivedCount(svc), "a self-forged mirrored EB is not 'received'");
    assertTrue(svc.status().contains("EBs forged=1"), "it counts as forged instead");
  }
}
