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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Q4 single-peer half. A newly linked forward block is {@code AddedToCurrentChain}. A block the
 * store already holds, and a refused adopt, emit nothing. A {@code SinglePeerForkReorg.offer} that
 * switches emits {@code SwitchedToAFork} from the store switch itself, as upstream ChainSel does; a
 * {@code BUFFERED} offer never reaches the switch and emits nothing.
 */
final class LocliFollowerAdoptionTest {

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHash() {
    byte[] concat = new byte[EMPTY_BODY.size() * 32];
    for (int i = 0; i < EMPTY_BODY.size(); i++) {
      System.arraycopy(Blake2b.hash256(EMPTY_BODY.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] conwayHeader(long blockNo, long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(bodyHash())
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] header) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static NodeFollower.DecodedBlock decoded(byte[] header) {
    BlockView view = BlockView.decode(conwayBlock(header));
    return new NodeFollower.DecodedBlock(view, ConwayBlockBody.decode(view.bodySegments()));
  }

  private static final class TraceCapture implements AutoCloseable {
    final StringBuilder out = new StringBuilder();
    private final LocliTraceEmitter previous;

    TraceCapture() {
      previous = LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
    }

    List<String> adoption() {
      return out.toString().lines().filter(line -> line.contains("AddBlockEvent")).toList();
    }

    @Override
    public void close() {
      if (previous == null) {
        LocliTraceHookup.clearInstalledForTests();
      } else {
        LocliTraceHookup.setInstalledForTests(previous);
      }
    }
  }

  private static final class RecordingSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  @Test
  void forwardAdoptEmitsOneAddedToCurrentChainAndARepeatEmitsNothing(@TempDir java.nio.file.Path dir) {
    try (TraceCapture trace = new TraceCapture();
        ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      byte[] first = conwayHeader(1, 7);
      NodeFollower.adoptDecodedBlock(
          db, new RecordingSink(), null, null, first, decoded(first), StageTimer.NOOP);
      NodeFollower.adoptDecodedBlock(
          db, new RecordingSink(), null, null, first, decoded(first), StageTimer.NOOP);
      byte[] refused = conwayHeader(2, 8);
      NodeFollower.adoptDecodedBlock(
          db, new RecordingSink(), null, null, refused, decoded(refused), StageTimer.NOOP);

      BlockHeader adopted = BlockHeader.decodeConway(first);
      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), trace.out.toString());
      assertTrue(lines.get(0).contains("\"kind\":\"AddedToCurrentChain\""));
      assertTrue(
          lines
              .get(0)
              .contains(
                  "\"newtip\":\""
                      + LocliTraceHookup.hex(adopted.headerHash())
                      + "@"
                      + adopted.slot()
                      + "\""));
      assertFalse(lines.get(0).contains("chainLengthDelta"));
      assertFalse(lines.get(0).contains("SwitchedToAFork"));
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
      assertFalse(trace.out.toString().contains(LocliTraceHookup.hex(BlockHeader.decodeConway(refused).headerHash())));
    }
  }

  @Test
  void singlePeerSwitchEmitsSwitchedToAForkAtTheSwitch(@TempDir java.nio.file.Path dir) {
    // Round 11 item 2: the offer's store switch emits the line (one switch is one event), like
    // upstream — there is no post-hoc traceSinglePeerReorg anymore. A refusal emits nothing (see
    // ReorgCoordinatorTest.refusedSwitchEmitsNothing).
    try (TraceCapture trace = new TraceCapture();
        ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      RecordingSink sink = new RecordingSink();
      for (int n = 0; n <= 2; n++) {
        byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
        db.addBlock(stored(n, 0, prev));
        sink.applyBlock(new LedgerPoint(100L * n, hash(n)), new byte[] {(byte) n});
      }
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true);
      SinglePeerForkReorg.Result switched = producer.offer(fork(2, 1, hash(1)), null);
      assertEquals(SinglePeerForkReorg.Result.SWITCHED, switched);

      List<String> lines = trace.adoption();
      assertEquals(1, lines.size(), "the switch emits one line: " + trace.out);
      assertTrue(lines.get(0).contains("\"ns\":\"ChainDB.AddBlockEvent.SwitchedToAFork\""));
      assertTrue(lines.get(0).contains("\"kind\":\"TraceAddBlockEvent.SwitchedToAFork\""));
      assertTrue(
          lines
              .get(0)
              .contains(
                  "\"newtip\":\""
                      + LocliTraceHookup.hex(stored(2, 1, hash(1)).hash())
                      + "@200\""));
      assertFalse(lines.get(0).contains("AddedToCurrentChain"));
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
    }
  }

  @Test
  void bufferedForkOfferEmitsNothing(@TempDir java.nio.file.Path dir) {
    // A fork block below the tip that does not yet outgrow it is buffered, not switched to, so
    // no adoption line may appear (the coordinator is never reached).
    try (TraceCapture trace = new TraceCapture();
        ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      RecordingSink sink = new RecordingSink();
      for (int n = 0; n <= 3; n++) {
        byte[] prev = n == 0 ? new byte[0] : hash(n - 1);
        db.addBlock(stored(n, 0, prev));
        sink.applyBlock(new LedgerPoint(100L * n, hash(n)), new byte[] {(byte) n});
      }
      SinglePeerForkReorg producer = new SinglePeerForkReorg(db, sink, true);
      SinglePeerForkReorg.Result buffered = producer.offer(fork(2, 1, hash(1)), null);
      assertEquals(SinglePeerForkReorg.Result.BUFFERED, buffered);

      assertEquals(List.of(), trace.adoption(), trace.out.toString());
      assertFalse(trace.out.toString().contains("AdoptedBlock"));
    }
  }

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block stored(int n, int variant, byte[] prev) {
    byte[] hash = hash(n);
    hash[30] = (byte) variant;
    return new ChainDb.Block(
        n, 100L * n, hash, prev, new byte[] {(byte) n}, new byte[] {(byte) (n + 50)});
  }

  private static ReorgCoordinator.ForkBlock fork(int n, int variant, byte[] prev) {
    ChainDb.Block block = stored(n, variant, prev);
    return new ReorgCoordinator.ForkBlock(
        block, new LedgerPoint(block.slotNo(), block.hash()), new byte[] {(byte) (n + 200)});
  }
}
