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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.bench.ReplayBenchmarkMain.ReplayResult;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spec for the network-free replay driver {@link ReplayBenchmarkMain#replayOnce}: it decodes each
 * corpus block once, adopts it through the real {@code adoptDecodedBlock} path, and reaches the
 * corpus tip — with each stage timed. Uses a small hand-built chain of empty-body Conway blocks so
 * the test needs no snapshot or network.
 */
class ReplayBenchmarkTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80}, // transaction_bodies = []
          new byte[] {(byte) 0x80}, // transaction_witness_sets = []
          new byte[] {(byte) 0xA0}, // auxiliary_data_set = {}
          new byte[] {(byte) 0x80}); // invalid_transactions = []

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /**
   * A Conway header [header_body(10), kes_sig], with a chosen block number, slot, and prev_hash.
   */
  private static byte[] header(long blockNo, long slot, byte[] prevHash) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeArrayHeader(10);
    w.writeUInt(blockNo).writeUInt(slot);
    if (prevHash == null) {
      w.writeNull();
    } else {
      w.writeBytes(prevHash);
    }
    return w.writeBytes(filled(32, 0x11)) // issuer_vkey
        .writeBytes(filled(32, 0x22)) // vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // vrf_cert
        .writeUInt(4) // block_body_size
        .writeBytes(bodyHashOf(EMPTY_BODY)) // block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // [protocol_version]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] header) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + EMPTY_BODY.size())
            .writeEncoded(header);
    for (byte[] seg : EMPTY_BODY) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  /** A no-op ledger sink: lets addBlock succeed so the chain advances, applies nothing. */
  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  @Test
  void replaysACorpusToItsTipTimingEachStage(@TempDir java.nio.file.Path dir) throws IOException {
    // A linked 3-block chain (each block's prev_hash = the previous header's hash).
    List<BlockCorpus.ExportBlock> blocks = new ArrayList<>();
    byte[] prev = null;
    for (int i = 1; i <= 3; i++) {
      byte[] hdr = header(i, 99 + i, prev);
      byte[] raw = conwayBlock(hdr);
      byte[] hash = Blake2b.hash256(hdr); // == BlockView.headerHash()
      blocks.add(new BlockCorpus.ExportBlock(99 + i, i, hash, raw));
      prev = hash;
    }
    java.nio.file.Path corpusDir = dir.resolve("corpus");
    BlockCorpus.export(
        corpusDir,
        new BlockCorpus.ExportMeta("preprod", 99, filled(32, 0xEE), "test", "2026-06-14"),
        blocks.iterator());

    try (BlockCorpus corpus = BlockCorpus.load(corpusDir);
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      RecordingStageTimer timer = new RecordingStageTimer();
      ReplayResult r =
          ReplayBenchmarkMain.replayOnce(corpus, chainDb, new NoopSink(), null, null, null, timer);

      assertTrue(r.correct(), "the replay reached the corpus's recorded tip");
      assertEquals(3, r.blocks());
      assertEquals(102, r.tipSlot());
      assertEquals(3, r.tipBlockNo());
      // Decode is timed twice per block (view + body); persist + apply once per block.
      assertEquals(6, timer.count(StageTimer.Stage.DECODE));
      assertEquals(3, timer.count(StageTimer.Stage.PERSIST));
      assertEquals(3, timer.count(StageTimer.Stage.APPLY));
      assertEquals(0, timer.count(StageTimer.Stage.WITNESS_VERIFY), "no validator configured");
      assertEquals(0, timer.count(StageTimer.Stage.MEMPOOL), "no mempool configured");
    }
  }

  @Test
  void reportsIncorrectWhenTheChainDoesNotReachTheCorpusTip(@TempDir java.nio.file.Path dir)
      throws IOException {
    // Two blocks that do NOT link (block 2's prev_hash is wrong), so adoption stops after #1 and
    // the chain never reaches the corpus tip — the correctness gate must catch it.
    byte[] hdr1 = header(1, 100, null);
    byte[] hdr2 = header(2, 101, filled(32, 0x00)); // wrong prev — does not link to #1
    List<BlockCorpus.ExportBlock> blocks =
        List.of(
            new BlockCorpus.ExportBlock(100, 1, Blake2b.hash256(hdr1), conwayBlock(hdr1)),
            new BlockCorpus.ExportBlock(101, 2, Blake2b.hash256(hdr2), conwayBlock(hdr2)));
    java.nio.file.Path corpusDir = dir.resolve("corpus");
    BlockCorpus.export(
        corpusDir,
        new BlockCorpus.ExportMeta("preprod", 99, filled(32, 0xEE), "test", "2026-06-14"),
        blocks.iterator());

    try (BlockCorpus corpus = BlockCorpus.load(corpusDir);
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      ReplayResult r =
          ReplayBenchmarkMain.replayOnce(
              corpus, chainDb, new NoopSink(), null, null, null, new RecordingStageTimer());
      assertTrue(!r.correct(), "a chain that never reaches the corpus tip is reported incorrect");
    }
  }

  @Test
  void replayRunsTheHeaderMonitorPerBlockInChainOrder(@TempDir java.nio.file.Path dir)
      throws IOException {
    // G1 offline header gate wiring: a corpus replayed WITH a HeaderMonitor runs check() on each
    // block's unwrapped header, in chain order. These synthetic headers carry no real KES/VRF, so
    // each is reported as a Praos divergence — which proves the monitor IS invoked per block. (The
    // real offline gate seeds the monitor from a snapshot over a real corpus and expects ZERO
    // divergences across epoch boundaries; here we assert only the wiring.)
    List<BlockCorpus.ExportBlock> blocks = new ArrayList<>();
    byte[] prev = null;
    for (int i = 1; i <= 3; i++) {
      byte[] hdr = header(i, 99 + i, prev);
      blocks.add(new BlockCorpus.ExportBlock(99 + i, i, Blake2b.hash256(hdr), conwayBlock(hdr)));
      prev = Blake2b.hash256(hdr);
    }
    java.nio.file.Path corpusDir = dir.resolve("corpus");
    BlockCorpus.export(
        corpusDir,
        new BlockCorpus.ExportMeta("preview", 99, filled(32, 0xEE), "test", "2026-06-15"),
        blocks.iterator());

    HeaderMonitor monitor = headerMonitor();
    try (BlockCorpus corpus = BlockCorpus.load(corpusDir);
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      ReplayBenchmarkMain.replayOnce(
          corpus, chainDb, new NoopSink(), null, null, monitor, new RecordingStageTimer());
    }
    assertEquals(3, monitor.checkedCount(), "the monitor validated every block's header, in order");
    assertEquals(3, monitor.divergenceCount(), "synthetic headers (no real crypto) each diverge");
  }

  /**
   * A HeaderMonitor seeded for the test issuer (the {@link #header} helper's 0x11 vkey), epoch 0.
   */
  private static HeaderMonitor headerMonitor() {
    byte[] issuer = filled(32, 0x11);
    byte[] poolId = Blake2b.hash224(issuer);
    PoolDistribution distr =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(poolId, filled(32, 0x01), 1, 100, 1_000_000)),
            1_000_000);
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        distr,
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432),
        129_600,
        62);
  }
}
