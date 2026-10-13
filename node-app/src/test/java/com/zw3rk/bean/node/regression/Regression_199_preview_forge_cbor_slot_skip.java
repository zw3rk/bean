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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.MempoolPruneBlockSink;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.node.forge.ProducerService;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for issue #199 — the 2026-07-16 preview/preprod forge-path defect: {@code block
 * producer: slot skipped on error: CborException: expected unsigned integer (major type 0) but
 * found major type 4} on <b>every</b> Conway forge (preview 66/66, preprod 117/117 forged slots;
 * leios/Dijkstra unaffected).
 *
 * <p><b>Root cause.</b> Commit {@code 0ce31f46b} (rebased twin {@code f4059500e}, first shipped in
 * bundle {@code afe89bfdb} on 2026-07-16 01:09Z) added the post-forge mempool drain {@code
 * MempoolPruneBlockSink.blockTxIds(forged.block())} to {@code ProducerWiring}'s {@code onForged}
 * hook. On the <b>Conway</b> arm, {@link com.zw3rk.bean.consensus.ForgeLoop.Forged#block()}
 * carries the <b>bare</b> {@code conway_block} ({@code [header, tx_bodies, …]} — the era envelope
 * is added separately for the ChainDb/wire copy), while {@link BlockView#decode(byte[])} expects
 * the era-wrapped {@code cardanoBlock} union arm ({@code [eraIdx, eraBlock]}). Decoding the bare
 * block reads the header (an array, major type 4) where the era index (a uint, major type 0)
 * belongs → {@link CborException}. The Dijkstra arms forge the union-arm form into {@code
 * Forged.block()}, which is why leios never threw.
 *
 * <p><b>Blast radius.</b> The hook runs inside the consolidated producer's per-slot bookkeeping
 * loop whose only guard was the loop-level catch ({@code ProducerService} "slot skipped on error"),
 * so one pool's hook failure aborted the <em>rest of the slot pass</em> — the remaining pools'
 * leadership/adoption bookkeeping and the boundary sleep. (The forge itself was never lost: the
 * block is appended + announced before the hook runs.)
 *
 * <p>Two facets, two fixes: (1) {@code blockTxIds} must accept the bare Conway forge-path block;
 * (2) per-outcome bookkeeping must be isolated so a single item's failure cannot abort the pass.
 */
final class Regression_199_preview_forge_cbor_slot_skip {

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in =
        Regression_199_preview_forge_cbor_slot_skip.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  /**
   * Derive the exact bytes the Conway forge path hands the drain: the <b>bare</b> {@code
   * conway_block} — the era-wrapped fixture with its {@code [eraIdx, …]} envelope stripped
   * (byte-identical to what {@code BlockForge.assembleBlock} produces and {@code ForgeLoop} puts in
   * {@code Forged.block()} on the Conway arm).
   */
  private static byte[] bareConwayBlock(byte[] wrapped) {
    byte[] union = BlockView.unwrapFetchedBlock(wrapped); // strip optional tag-24
    CborReader r = new CborReader(MemorySegment.ofArray(union));
    r.readArrayHeader(); // cardanoBlock = [eraIdx, eraBlock]
    long era = r.readUInt();
    assertEquals(BlockView.CONWAY_BLOCK, era, "fixture must be a Conway block");
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /** Facet 1 — the defect byte shape: the bare Conway forge block must yield the same tx ids. */
  @Test
  void bareConwayForgeBlockYieldsTheSameTxIdsAsTheWrappedForm() throws IOException {
    byte[] wrapped = fixture("/block/preview-conway-block-txs.cbor");
    List<byte[]> viaWire = MempoolPruneBlockSink.blockTxIds(wrapped);
    assertFalse(viaWire.isEmpty(), "the fixture block carries transactions");

    // RED before the fix: this threw CborException "expected unsigned integer (major type 0) but
    // found major type 4" — the live preview/preprod failure on every forged Conway slot.
    byte[] bare = bareConwayBlock(wrapped);
    List<byte[]> viaForge =
        assertDoesNotThrow(
            () -> MempoolPruneBlockSink.blockTxIds(bare),
            "the forge-path (bare) Conway block must be drainable");

    assertEquals(viaWire.size(), viaForge.size(), "same transactions either way");
    for (int i = 0; i < viaWire.size(); i++) {
      assertArrayEquals(viaWire.get(i), viaForge.get(i), "tx id " + i + " matches");
    }
  }

  /**
   * Negative pairing: undecodable bytes still fail loudly (no silent wrong-era guess).
   *
   * <p>An era-tagged block is a pair (ouroboros-consensus {@code 0ce94ef215}, {@code
   * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/HardFork/Combinator/AcrossEras.hs:145-149},
   * {@code decodeNS}: {@code enforceSize "decodeNS" 2}). A pair whose era bean does not parse
   * yields no ids; an array that is not a pair is not a block and is refused (C18), not read as an
   * unparsed era.
   */
  @Test
  void garbageBytesStillFailLoudly() {
    byte[] unparsedEra = {(byte) 0x82, 0x01, 0x02}; // [1, 2] — an era bean does not parse
    assertTrue(
        MempoolPruneBlockSink.blockTxIds(unparsedEra).isEmpty(),
        "an unrecognisable era arm yields no ids (never a wrong-era decode)");

    byte[] garbage = {(byte) 0x83, 0x01, 0x02, 0x03}; // [1,2,3] — no era arm, no header
    assertThrows(
        CborException.class,
        () -> MempoolPruneBlockSink.blockTxIds(garbage),
        "an era wrapper that is not a pair is refused, not skipped as an unparsed era");
  }

  /**
   * Facet 2 — pass isolation: one outcome's bookkeeping failure (here the exact live exception
   * shape) must not abort the remaining outcomes' bookkeeping, and must not propagate to the
   * producer loop (where it would skip the rest of the slot pass).
   */
  @Test
  void oneOutcomesBookkeepingFailureDoesNotAbortTheSlotPass() {
    List<ProducerService.PoolForge> outcomes = new ArrayList<>();
    for (String poolId : List.of("aa", "bb", "cc")) {
      outcomes.add(
          new ProducerService.PoolForge(
              new ProducerService.PoolProducer(
                  null, null, poolId, new java.util.concurrent.atomic.AtomicLong(), null),
              Optional.empty(),
              0L,
              BlockProducer.OutcomeReason.NOT_LED,
              Boolean.FALSE));
    }

    List<String> processed = new ArrayList<>();
    assertDoesNotThrow(
        () ->
            ProducerService.emitOutcomesIsolated(
                42L,
                outcomes,
                pf -> {
                  processed.add(pf.pool().poolId());
                  if (pf.pool().poolId().equals("bb")) {
                    throw new CborException(
                        "expected unsigned integer (major type 0) but found major type 4");
                  }
                }),
        "a single pool's bookkeeping failure must be quarantined, not abort the pass");
    assertEquals(
        List.of("aa", "bb", "cc"),
        processed,
        "every outcome's bookkeeping ran despite the mid-pass failure");
  }
}
