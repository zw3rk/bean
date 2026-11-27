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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The replay-time nonce fold ({@link NonceFoldSink}) delegates every block to the inner ledger
 * sink and folds its header into the single-peer Praos monitor — in order, or fails the boot
 * closed. A skipped fold would leave the nonce behind the ledger (the pre-freeze-boot η hole);
 * a reordered one would corrupt it.
 */
final class NonceFoldSinkTest {

  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces snapshotSeed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x0E)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static HeaderMonitor monitor() {
    return new HeaderMonitor(
        snapshotSeed(),
        0,
        TEN_SLOT_EPOCHS,
        new PoolDistribution(List.of(), 0),
        Map.of(),
        Ratio.of(1, 20),
        2L,
        129_600,
        62);
  }

  private static byte[] headerBody(long slot, int vrfByte, byte[] prevHash) {
    com.zw3rk.bean.cbor.CborWriter body =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(slot);
    if (prevHash == null) {
      body.writeNull();
    } else {
      body.writeBytes(prevHash);
    }
    return body
        .writeBytes(filled(32, 0xAB))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrfByte & 0xFF))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(filled(32, 0x55))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x88))
        .toByteArray();
  }

  /** A recording inner sink: counts applies, tracks its point, records rollbacks. */
  private static final class RecordingSink implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();
    final List<LedgerPoint> rolledBack = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rolledBack.add(point);
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return applied.isEmpty() ? Optional.empty() : Optional.of(applied.get(applied.size() - 1));
    }
  }

  private static BlockHeader decoded(byte[] headerBytes) {
    return BlockHeader.decodeConway(headerBytes);
  }

  private static PreDecodedBlock decodedPre(BlockHeader h, byte[] rawBlock) {
    BlockView view =
        new BlockView(BlockView.CONWAY_BLOCK, h, h.rawHeader(), List.of(), rawBlock);
    return new PreDecodedBlock(
        new LedgerPoint(h.slot(), h.headerHash()), rawBlock, List.of(), true, view, null, null);
  }

  @Test
  void applyDecodedDelegatesAndFoldsTheViewHeader() {
    RecordingSink inner = new RecordingSink();
    HeaderMonitor m = monitor();
    NonceFoldSink sink = new NonceFoldSink(inner, m);

    byte[] hdr = headerBody(3, 3, filled(32, 3));
    BlockHeader h = decoded(hdr);
    byte[] raw = HeaderMonitorReplayFoldTest.blockShell(hdr);
    sink.applyDecoded(decodedPre(h, raw));

    assertEquals(1, inner.applied.size(), "inner sink sees the block");
    Nonce expectedEvolving =
        snapshotSeed().evolving().combine(Nonce.fromVrfOutput(h.vrfOutput()));
    assertArrayEquals(
        expectedEvolving.value(), m.nonces().evolving().value(), "monitor folded the header");
    assertArrayEquals(
        expectedEvolving.value(),
        m.nonces().candidate().value(),
        "pre-freeze candidate tracks evolving");
  }

  @Test
  void applyBlockFoldsByDecodingTheHeaderFromTheBlockBytes() {
    RecordingSink inner = new RecordingSink();
    HeaderMonitor m = monitor();
    NonceFoldSink sink = new NonceFoldSink(inner, m);

    byte[] hdr4 = headerBody(4, 4, filled(32, 4));
    BlockHeader h4 = decoded(hdr4);
    byte[] raw4 = HeaderMonitorReplayFoldTest.blockShell(hdr4);
    byte[] hdr5 = headerBody(5, 5, filled(32, 5));
    BlockHeader h5 = decoded(hdr5);
    byte[] raw5 = HeaderMonitorReplayFoldTest.blockShell(hdr5);
    sink.applyBlock(new LedgerPoint(h4.slot(), h4.headerHash()), raw4);
    sink.applyBlock(new LedgerPoint(h5.slot(), h5.headerHash()), raw5, List.of());

    assertEquals(2, inner.applied.size(), "both applyBlock arms delegate");
    Nonce once = snapshotSeed().evolving().combine(Nonce.fromVrfOutput(h4.vrfOutput()));
    Nonce twice = once.combine(Nonce.fromVrfOutput(h5.vrfOutput()));
    assertArrayEquals(twice.value(), m.nonces().evolving().value());
  }

  @Test
  void reDecodeCarrierFallsBackToTheBlockBytes() {
    RecordingSink inner = new RecordingSink();
    HeaderMonitor m = monitor();
    NonceFoldSink sink = new NonceFoldSink(inner, m);

    byte[] hdr = headerBody(5, 5, filled(32, 5));
    BlockHeader h = decoded(hdr);
    byte[] raw = HeaderMonitorReplayFoldTest.blockShell(hdr);
    PreDecodedBlock carrier =
        PreDecodedBlock.reDecode(new LedgerPoint(h.slot(), h.headerHash()), raw, List.of());
    sink.applyDecoded(carrier);

    assertEquals(1, inner.applied.size());
    Nonce expectedEvolving =
        snapshotSeed().evolving().combine(Nonce.fromVrfOutput(h.vrfOutput()));
    assertArrayEquals(expectedEvolving.value(), m.nonces().evolving().value());
  }

  @Test
  void unparseableBlockFailsClosedAfterTheInnerApply() {
    RecordingSink inner = new RecordingSink();
    HeaderMonitor m = monitor();
    NonceFoldSink sink = new NonceFoldSink(inner, m);

    byte[] garbage = new byte[] {0x01, 0x02, 0x03};
    assertThrows(
        IllegalStateException.class,
        () -> sink.applyBlock(new LedgerPoint(6, filled(32, 6)), garbage));
    assertEquals(1, inner.applied.size(), "the inner sink applied first (documented order)");
    assertArrayEquals(
        snapshotSeed().evolving().value(),
        m.nonces().evolving().value(),
        "the nonce never advances past a block it cannot fold");

    // An unparsed-era view with undecodable bytes fails the same way.
    BlockView sentinel = new BlockView(99, null, new byte[0], List.of(), garbage);
    PreDecodedBlock pre =
        new PreDecodedBlock(
            new LedgerPoint(7, filled(32, 7)), garbage, List.of(), true, sentinel, null, null);
    assertThrows(IllegalStateException.class, () -> sink.applyDecoded(pre));
  }

  @Test
  void nullMonitorIsAPurePassThrough() {
    RecordingSink inner = new RecordingSink();
    NonceFoldSink sink = new NonceFoldSink(inner, null);

    byte[] hdr = headerBody(3, 3, filled(32, 3));
    byte[] raw = HeaderMonitorReplayFoldTest.blockShell(hdr);
    sink.applyBlock(new LedgerPoint(3, filled(32, 3)), raw);
    sink.applyDecoded(
        PreDecodedBlock.reDecode(new LedgerPoint(3, filled(32, 3)), raw, List.of()));

    assertEquals(2, inner.applied.size(), "everything delegates, nothing folds, nothing throws");
  }

  @Test
  void rollbackRewindsBothSinks() {
    RecordingSink inner = new RecordingSink();
    HeaderMonitor m = monitor();
    NonceFoldSink sink = new NonceFoldSink(inner, m);

    byte[] hdr3 = headerBody(3, 3, filled(32, 3));
    BlockHeader h3 = decoded(hdr3);
    byte[] hdr4 = headerBody(4, 4, filled(32, 4));
    BlockHeader h4 = decoded(hdr4);
    LedgerPoint p3 = new LedgerPoint(h3.slot(), h3.headerHash());
    sink.applyDecoded(
        decodedPre(h3, HeaderMonitorReplayFoldTest.blockShell(hdr3)));
    sink.applyDecoded(
        decodedPre(h4, HeaderMonitorReplayFoldTest.blockShell(hdr4)));

    sink.rollbackTo(p3);

    assertEquals(List.of(p3), inner.rolledBack, "the inner sink rolled back");
    assertArrayEquals(
        snapshotSeed().evolving().combine(Nonce.fromVrfOutput(h3.vrfOutput())).value(),
        m.nonces().evolving().value(),
        "the monitor rewound to the checkpoint at the rollback point");
  }
}
