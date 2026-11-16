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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.leios.EbForge;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.node.forge.ForgeEbCap;
import com.zw3rk.bean.node.forge.ForgeEbComposition;
import com.zw3rk.bean.node.forge.ForgeEbSizeRange;
import com.zw3rk.bean.node.leios.LeiosProducerNotifier;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The EB caps count what the closure SERVES. Under W42 that is the 4-element block-inclusion form,
 * one byte more than a 3-element (Dijkstra) mempool envelope, and the reference sizes and {@code
 * EndorserBlock.totalTxBytes} count it. Counting {@code Mempool.Tx::size} let an EB overshoot its
 * drawn limit by up to a byte per transaction (70 of 189 own EBs on magic-164, up to 4,653 B),
 * which the forge then trimmed silently at the protocol cap.
 */
class ForgeEbServedBytesTest {

  private static final String[] KEYS = {
    ForgeEbComposition.COUNT_PROPERTY,
    ForgeEbComposition.SELECTION_PROPERTY,
    ForgeEbComposition.SEED_PROPERTY,
    ForgeEbComposition.COMPOSITION_PROPERTY,
    ForgeEbComposition.JOINT_TX_BYTES_PROPERTY,
    ForgeEbSizeRange.RANGE_PROPERTY,
    ForgeEbSizeRange.SEED_PROPERTY,
    ForgeEbCap.MAX_TXS_PROPERTY,
    ForgeEbCap.MAX_BYTES_PROPERTY,
  };

  private final Map<String, String> saved = new HashMap<>();

  private void set(String key, String value) {
    if (!saved.containsKey(key)) {
      saved.put(key, System.getProperty(key));
    }
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private void clearAll() {
    for (String k : KEYS) {
      set(k, null);
    }
  }

  @AfterEach
  void restore() {
    LeiosPrototype.resetForTesting();
    for (Map.Entry<String, String> e : saved.entrySet()) {
      if (e.getValue() == null) {
        System.clearProperty(e.getKey());
      } else {
        System.setProperty(e.getKey(), e.getValue());
      }
    }
    ForgeEbCap.setBlockInclusionSource(null);
    ForgeEbSizeRange.setProtocolMaxSource(null);
    ForgeEbComposition.setReferencesCapacitySource(null);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway 4-element standalone tx spending {@code (id(seed), 0)} with {@code outputs}. */
  private static byte[] standalone(int seed, int outputs) {
    byte[] input = filled(32, 0);
    input[0] = (byte) (seed >>> 8);
    input[1] = (byte) seed;
    input[31] = 0x5A;
    CborWriter w = new CborWriter().writeMapHeader(3);
    w.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(input).writeUInt(0);
    w.writeUInt(1).writeArrayHeader(outputs);
    for (int i = 0; i < outputs; i++) {
      // Bits 1..3 of the header nibble are unused and fail the decode of an output (F4).
      byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10 + (i & 0x3F));
      address[0] &= (byte) 0xF1;
      w.writeMapHeader(2).writeUInt(0).writeBytes(address).writeUInt(1);
      w.writeUInt(1_000_000L + i);
    }
    w.writeUInt(2).writeUInt(0);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(w.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** The tx held in the native Dijkstra 3-element shape, as a W42 mempool stores it. */
  private static Mempool.Tx dijkstra(int seed, int outputs) {
    return Mempool.Tx.decode(standalone(seed, outputs)).asDijkstraShape();
  }

  /** Independent Dijkstra txs of mixed sizes (1..40 outputs). */
  private static List<Mempool.Tx> pool(int n) {
    List<Mempool.Tx> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(dijkstra(i + 1, 1 + (i * 7) % 40));
    }
    return txs;
  }

  private static long served(Mempool.Tx tx) {
    return TxEnvelope.blockInclusionOf(tx.standaloneCbor().orElseThrow()).length;
  }

  private static long servedSum(List<Mempool.Tx> txs) {
    long sum = 0;
    for (Mempool.Tx tx : txs) {
      sum += served(tx);
    }
    return sum;
  }

  private static long sizeSum(List<Mempool.Tx> txs) {
    long sum = 0;
    for (Mempool.Tx tx : txs) {
      sum += tx.size();
    }
    return sum;
  }

  @Test
  void theClosureSizeIsTheLengthOfTheServedSplice() {
    Mempool.Tx conway = Mempool.Tx.decode(standalone(1, 3));
    byte[] c = conway.standaloneCbor().orElseThrow();
    assertEquals(0x84, c[0] & 0xFF);
    assertEquals(c.length, conway.closureSize(false));
    assertEquals(TxEnvelope.blockInclusionOf(c).length, conway.closureSize(true));
    assertEquals(conway.size(), conway.closureSize(true), "4-element: the flag only moves");

    Mempool.Tx dij = dijkstra(1, 3);
    byte[] d = dij.standaloneCbor().orElseThrow();
    assertEquals(0x83, d[0] & 0xFF);
    assertEquals(dij.size(), dij.closureSize(false));
    assertEquals(TxEnvelope.blockInclusionOf(d).length, dij.closureSize(true));
    assertEquals(dij.size() + 1L, dij.closureSize(true), "3-element: one is_valid byte more");

    ForgeEbCap.setBlockInclusionSource(() -> true);
    assertEquals(dij.size() + 1L, ForgeEbCap.servedSize(dij));
    ForgeEbCap.setBlockInclusionSource(() -> false);
    assertEquals(dij.size(), ForgeEbCap.servedSize(dij));
    ForgeEbCap.setBlockInclusionSource(null);
    assertEquals(dij.size(), ForgeEbCap.servedSize(dij), "no source: the standalone form");
  }

  @Test
  void thePrefixCapCountsServedBytes() {
    List<Mempool.Tx> txs = pool(10);
    long budget = sizeSum(txs); // what the mempool sizes say fits all ten
    ForgeEbCap.setBlockInclusionSource(() -> false);
    assertEquals(10, ForgeEbCap.prefix(txs, 0, budget).size(), "standalone form: all fit");
    ForgeEbCap.setBlockInclusionSource(() -> true);
    List<Mempool.Tx> kept = ForgeEbCap.prefix(txs, 0, budget);
    assertEquals(9, kept.size(), "served form: ten served bytes over, the last one is cut");
    assertTrue(servedSum(kept) <= budget, servedSum(kept) + " > " + budget);
  }

  @Test
  void aDrawnByteLimitHoldsInServedBytesOnTheFifoPath() {
    clearAll();
    List<Mempool.Tx> txs = pool(30);
    long limit = sizeSum(txs.subList(0, 20)); // the old unit's exact fit for 20
    ForgeEbCap.setBlockInclusionSource(() -> true);
    set(ForgeEbSizeRange.RANGE_PROPERTY, limit + "-" + limit);
    List<Mempool.Tx> kept = ProducerWiring.capEbOverflow(txs, 40L, ForgeTelemetrySink.DIRECT);
    assertEquals(19, kept.size());
    assertTrue(servedSum(kept) <= limit, servedSum(kept) + " > drawn " + limit);
  }

  @Test
  void everyMixedPolicyStaysWithinTheDrawnLimitInServedBytes() {
    clearAll();
    List<Mempool.Tx> txs = pool(60);
    ForgeEbCap.setBlockInclusionSource(() -> true);
    set(ForgeEbSizeRange.RANGE_PROPERTY, "2000-12000");
    set(ForgeEbSizeRange.SEED_PROPERTY, "3");
    set(ForgeEbComposition.COUNT_PROPERTY, "2-50");
    set(ForgeEbComposition.SELECTION_PROPERTY, "mixed");
    set(ForgeEbComposition.SEED_PROPERTY, "4");
    ForgeEbComposition comp = ForgeEbComposition.shared();
    ForgeEbSizeRange range = ForgeEbSizeRange.shared();
    assertNotNull(comp);
    assertNotNull(range);
    for (long slot = 100; slot < 160; slot++) {
      List<Mempool.Tx> kept = ProducerWiring.capEbOverflow(txs, slot, ForgeTelemetrySink.DIRECT);
      long drawn = range.drawnAt(slot);
      assertTrue(servedSum(kept) <= drawn, "slot " + slot + ": " + servedSum(kept) + " > " + drawn);
      assertEquals(servedSum(kept), comp.appliedAt(slot).keptBytes(), "kept bytes are served");
      assertEquals(range.appliedAt(slot), ProducerWiring.appliedEbBytesAt(slot));
    }
  }

  @Test
  void theJointPointOwnsTheByteLimitAndHoldsInServedBytes() {
    clearAll();
    List<Mempool.Tx> txs = pool(120);
    long ceiling = 40_000L; // a small sizeEbTx so the mempool exceeds it
    ForgeEbCap.setBlockInclusionSource(() -> true);
    ForgeEbSizeRange.setProtocolMaxSource(slot -> ceiling);
    ForgeEbComposition.setReferencesCapacitySource(slot -> 307_995L);
    set(ForgeEbSizeRange.RANGE_PROPERTY, "1000000-2000000"); // not drawn in joint mode
    set(ForgeEbComposition.COMPOSITION_PROPERTY, "joint");
    set(ForgeEbComposition.JOINT_TX_BYTES_PROPERTY, "100-2000");
    set(ForgeEbComposition.SEED_PROPERTY, "8");
    ForgeEbComposition comp = ForgeEbComposition.shared();
    assertTrue(comp.joint());
    int hits = 0;
    for (long slot = 200; slot < 300; slot++) {
      List<Mempool.Tx> kept = ProducerWiring.capEbOverflow(txs, slot, ForgeTelemetrySink.DIRECT);
      long targetBytes = comp.targetBytesAt(slot);
      long targetTxs = comp.targetAt(slot);
      assertTrue(targetBytes > 0 && targetBytes <= ceiling, "joint byte target " + targetBytes);
      assertEquals(ForgeEbComposition.Policy.JOINT, comp.policyAt(slot));
      long sum = servedSum(kept);
      assertTrue(sum <= targetBytes, "slot " + slot + ": " + sum + " > " + targetBytes);
      assertTrue(kept.size() <= targetTxs);
      assertEquals(sum, comp.appliedAt(slot).keptBytes());
      assertEquals(0L, ForgeEbSizeRange.shared().drawnAt(slot), "no range draw under joint");
      assertEquals(
          targetBytes,
          ProducerWiring.appliedEbBytesAt(slot),
          "the adaptive tracker judges a joint EB against its byte target, not 0");
      if (kept.size() == targetTxs || targetBytes - sum <= 2_000) {
        hits++;
      }
    }
    assertTrue(hits >= 90, "hits " + hits);
  }

  @Test
  void aProtocolCapTrimInTheForgeIsCounted() {
    clearAll();
    List<Mempool.Tx> txs = pool(3);
    long oneServed = served(txs.get(0));
    Mempool mempool = new Mempool(Map.of(), new ProtocolParams(0, 0), -1, 1 << 20);
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), oneServed);
    long ebs = LeiosProducerNotifier.protocolTrimmedEbs();
    long cut = LeiosProducerNotifier.protocolTrimmedTxs();
    Optional<EndorserBlock> eb =
        notifier.forgeFrom(500L, txs, 600L, oneServed, WireGeneration.W42, 308_000L);
    assertTrue(eb.isPresent());
    assertEquals(1, eb.get().referenceCount());
    assertEquals(oneServed, eb.get().totalTxBytes(), "the reference counts served bytes");
    assertEquals(ebs + 1, LeiosProducerNotifier.protocolTrimmedEbs());
    assertEquals(cut + 2, LeiosProducerNotifier.protocolTrimmedTxs());
    // An offer that fits is not a trim.
    LeiosProducerNotifier roomy =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 1 << 20);
    roomy.forgeFrom(501L, pool(3), 600L, 1 << 20, WireGeneration.W42, 308_000L);
    assertEquals(ebs + 1, LeiosProducerNotifier.protocolTrimmedEbs());
  }

  /** A producer service at W36 with sizeEb {@code sizeEb} and sizeEbTx 10,000,000. */
  private static LeiosProducerService producer(long sizeEb) {
    byte[] pool = new byte[28];
    for (int i = 0; i < pool.length; i++) {
      pool[i] = (byte) i;
    }
    Mempool mempool = new Mempool(Map.of(), new ProtocolParams(0, 0), -1, 1 << 20);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(List.of(pool)),
            List.of(pool),
            new LeiosParams(2, 20, 40, 90_000, sizeEb, 10_000_000, 1, 1, 3, 4),
            mempool,
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  void theProducerWiringInstallsTheForgeGenerationsClosureForm() {
    LeiosPrototype.resetForTesting();
    LeiosProducerService svc = producer(308_000L);
    ProducerWiring.installEbCapSources(svc);
    Mempool.Tx dij = dijkstra(9, 4);
    long slot = 1_000L;
    // W36 (unarmed, demo wire W36): the standalone envelope, no references bound.
    assertEquals(WireGeneration.W36, svc.demoWireGeneration());
    assertEquals(false, svc.forgeServesBlockInclusion());
    assertEquals(dij.size(), ForgeEbCap.servedSize(dij));
    assertEquals(0L, ForgeEbComposition.referencesCapacityAt(slot));
    assertEquals(10_000_000L, ForgeEbComposition.bytesCeilingAt(slot), "the live sizeEbTx");
    // W41 demo wire: still the envelope, now with the references capacity.
    svc.setDemoWireGeneration(WireGeneration.W41);
    assertEquals(false, svc.forgeServesBlockInclusion());
    assertEquals(dij.size(), ForgeEbCap.servedSize(dij));
    assertEquals(
        EbForge.w41ReferencesCapacity(308_000L), ForgeEbComposition.referencesCapacityAt(slot));
    // W42 armed: the block-inclusion form, one byte more for a 3-element envelope.
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(true, svc.forgeServesBlockInclusion());
    assertEquals(dij.size() + 1L, ForgeEbCap.servedSize(dij));
    assertEquals(served(dij), ForgeEbCap.servedSize(dij), "the splice the closure serves");
    // A W42 demo wire on an unarmed node serves the block form too.
    LeiosPrototype.resetForTesting();
    svc.setDemoWireGeneration(WireGeneration.W42);
    assertEquals(true, svc.forgeServesBlockInclusion());
    assertEquals(dij.size() + 1L, ForgeEbCap.servedSize(dij));
  }
}
