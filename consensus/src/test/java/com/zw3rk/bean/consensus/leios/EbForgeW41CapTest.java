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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 8): the rc-2026w41 EB forge keeps the EB's reference list within the reference
 * capacity of {@code maxEndorserBlockReferencesSize}, clamped to the 600 kB wire ceiling.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41): each transaction costs {@code
 * encodeLeiosEbItemSize} of its size, {@code 34 + cborIntBytesSize size} ({@code
 * txEbMeasureDijkstra}, {@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:835-842};
 * {@code ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:222-226});
 * an EB may hold {@code leiosReferencesCapacity param = param - min param 5} of them ({@code
 * leiosEndorserBlockCapacity}, {@code Mempool.hs:846-871}; {@code Leios/Types.hs:256-267}); the
 * forge takes the longest prefix within that and the closure budget ({@code splitAfterTxSizeOn},
 * {@code Mempool/Impl/Common.hs:684-689}) and asserts {@code encodeLeiosEbSize <=
 * maxLeiosEbBytesSize} = 600,000 ({@code Shelley/Ledger/Forge.hs:176-183}; {@code
 * LeiosDemoOnlyTestFetch.hs:217-218}), a value {@code guardLeiosWireLimit} keeps the parameter
 * within ({@code Mempool.hs:884-899}). The cardano-ledger trees the remediation pins carry the
 * parameter ({@code a8202cd7f3} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:221}) or not at all ({@code
 * cardano-ledger-conway-1.22.1.0}), and no forge rule. The W36 forge is unchanged: it reads no
 * reference bound.
 */
final class EbForgeW41CapTest {

  private static byte[] h(int n) {
    byte[] b = new byte[32];
    b[0] = (byte) n;
    b[1] = (byte) (n >>> 8);
    return b;
  }

  /** {@code n} references of transactions of {@code size} bytes each. */
  private static List<EndorserBlock.TxRef> refs(int n, long size) {
    List<EndorserBlock.TxRef> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      out.add(new EndorserBlock.TxRef(h(i + 1), size));
    }
    return out;
  }

  /** A 23-byte transaction's reference: a 34-byte hash and a one-byte size. */
  private static final long ITEM_23 = 34 + 1;

  @Test
  @DisplayName("(-) W41: the forge stops where the next reference passes the reference capacity")
  void w41StopsAtTheReferenceCapacity() {
    // Ten 23-byte transactions; a closure budget that binds nothing; a parameter whose capacity
    // (the parameter less the 5-byte framing) holds seven references exactly.
    long param = 5 + 7 * ITEM_23;
    EbForge.ForgeResult r =
        EbForge.forge(WireGeneration.W41, refs(10, 23), 1_000_000L, param, false);
    assertEquals(7, r.eb().referenceCount());
    long encoded = r.eb().encode().length;
    assertEquals(1 + 7 * ITEM_23, encoded, "cborIntBytesSize 7 + seven 35-byte references");
    assertTrue(encoded <= param, "the EB's encodeLeiosEbSize is within the parameter");
    assertEquals(encoded, r.rbFields().announcedEbSize(), "the header announces that size");
  }

  @Test
  @DisplayName("(=) W36: the same inputs forge every candidate, as before (no reference bound)")
  void w36ReadsNoReferenceBound() {
    long param = 5 + 7 * ITEM_23;
    EbForge.ForgeResult w36 =
        EbForge.forge(WireGeneration.W36, refs(10, 23), 1_000_000L, param, false);
    EbForge.ForgeResult before = EbForge.forge(refs(10, 23), 1_000_000L, false);
    assertEquals(10, w36.eb().referenceCount());
    assertEquals(before.eb(), w36.eb());
    assertEquals(before.rbFields(), w36.rbFields());
  }

  @Test
  @DisplayName("(+) W41: a reference list exactly at the capacity is forged; one byte less is not")
  void w41CapacityBoundaryIsInclusive() {
    assertEquals(
        7,
        EbForge.forge(WireGeneration.W41, refs(10, 23), 1_000_000L, 5 + 7 * ITEM_23, false)
            .eb()
            .referenceCount());
    assertEquals(
        6,
        EbForge.forge(WireGeneration.W41, refs(10, 23), 1_000_000L, 4 + 7 * ITEM_23, false)
            .eb()
            .referenceCount());
  }

  @Test
  @DisplayName("(+) W41: each reference costs 34 plus its size's minimal CBOR head")
  void w41ChargesEachReferenceItsEncodedWidth() {
    // Sizes 23, 100, 300 and 70,000 take 1, 2, 3 and 5 bytes: 35 + 36 + 37 + 39 = 147.
    List<EndorserBlock.TxRef> c =
        List.of(
            new EndorserBlock.TxRef(h(1), 23),
            new EndorserBlock.TxRef(h(2), 100),
            new EndorserBlock.TxRef(h(3), 300),
            new EndorserBlock.TxRef(h(4), 70_000),
            new EndorserBlock.TxRef(h(5), 23));
    EbForge.ForgeResult four = EbForge.forge(WireGeneration.W41, c, 1_000_000L, 5 + 147, false);
    assertEquals(4, four.eb().referenceCount());
    // The second route: the bytes of the EB as encoded, and upstream's formula over its pairs.
    List<DemoLeiosFetch.TxRef> pairs = new ArrayList<>();
    for (EndorserBlock.TxRef ref : four.eb().references()) {
      pairs.add(new DemoLeiosFetch.TxRef(ref.txHash(), ref.txSize()));
    }
    assertEquals(1 + 147, four.eb().encode().length);
    assertEquals(1 + 147, DemoLeiosFetch.announcedEbSize(pairs));
    assertEquals(
        3, EbForge.forge(WireGeneration.W41, c, 1_000_000L, 4 + 147, false).eb().referenceCount());
  }

  @Test
  @DisplayName("(+) W41: the closure budget still binds next to the reference capacity")
  void w41ClosureBudgetStillBinds() {
    EbForge.ForgeResult r =
        EbForge.forge(WireGeneration.W41, refs(10, 23), 46, 5 + 7 * ITEM_23, false);
    assertEquals(2, r.eb().referenceCount());
    assertEquals(46, r.eb().totalTxBytes());
  }

  @Test
  @DisplayName("600,000 / 600,001: the capacity of a parameter above the wire ceiling is clamped")
  void w41CapacityIsClampedToTheWireCeiling() {
    assertEquals(600_000, LeiosResourceLimits.W41_MAX_EB_BYTES);
    assertEquals(599_995, EbForge.w41ReferencesCapacity(600_000));
    assertEquals(599_995, EbForge.w41ReferencesCapacity(600_001));
    assertEquals(599_995, EbForge.w41ReferencesCapacity(Long.MAX_VALUE));
    assertEquals(599_994, EbForge.w41ReferencesCapacity(599_999));
    // A parameter below the framing leaves no room rather than wrapping to "no limit".
    assertEquals(0, EbForge.w41ReferencesCapacity(5));
    assertEquals(0, EbForge.w41ReferencesCapacity(3));
    assertEquals(0, EbForge.w41ReferencesCapacity(0));
  }

  @Test
  @DisplayName("(+) W41: a parameter below the framing forges an empty reference list")
  void w41TinyParameterFitsNothing() {
    assertEquals(
        0,
        EbForge.forge(WireGeneration.W41, refs(3, 23), 1_000_000L, 3, false).eb().referenceCount());
  }

  @Test
  @DisplayName("(+) W41: the EB stays within bean's 13,888-reference EB bound")
  void w41StaysWithinBeansReferenceCount() {
    // 14,000 empty transactions cost 35 bytes each: 17,142 would fit 600,000, bean holds 13,888.
    EbForge.ForgeResult r =
        EbForge.forge(WireGeneration.W41, refs(14_000, 0), 1_000_000L, 600_000, false);
    assertEquals(LeiosResourceLimits.MAX_TXS_PER_EB, r.eb().referenceCount());
    assertTrue(r.eb().encode().length <= 600_000);
  }
}
