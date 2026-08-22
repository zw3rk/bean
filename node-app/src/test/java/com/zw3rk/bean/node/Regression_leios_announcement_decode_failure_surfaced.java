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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * task #27 — {@link LeiosAnnouncementBlockSink}'s {@code observe} caught every {@code
 * RuntimeException} from decoding a header's {@code leios_announcement} with an <b>empty</b> catch
 * body: not one byte of output. An adopted (or self-forged) Dijkstra RB whose announcement bean
 * itself cannot decode therefore vanishes from {@link LeiosProducerService} with zero trace — no
 * committee seat, including bean's own, can ever be credited with voting on whatever EB it
 * announced, and nobody watching the node would know why. The fix logs the failure (slot + a short
 * hash + the cause) before continuing exactly as before — still best-effort, never wedging the
 * follow, but never silent either.
 */
final class Regression_leios_announcement_decode_failure_surfaced {

  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int seed) {
    byte[] b = new byte[28];
    java.util.Arrays.fill(b, (byte) seed);
    return b;
  }

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** A real, committee-bearing producer service — {@code onRbAnnouncement} is live, not stubbed. */
  private static LeiosProducerService producer() {
    byte[] p0 = pool(0x10);
    List<PoolStake> dist = List.of(new PoolStake(p0, 100));
    return LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(dist),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            emptyMempool(),
            new LeiosProducerStore())
        .orElseThrow();
  }

  private static LeiosAnnouncementBlockSink sinkFor(LeiosProducerService svc) {
    BlockSink noop = new FollowRegressionSupport.NoopSink();
    return new LeiosAnnouncementBlockSink(noop, () -> svc);
  }

  /**
   * (−) The defect, characterized: a header carrying a {@code leios_announcement} that is
   * syntactically present but not the documented {@code [hash32, size]} shape (here: a bare CBOR
   * uint) fails inside {@code observe}'s own parse — a real, non-mocked {@link RuntimeException},
   * not an adversarial wire message (the header itself already passed upstream validation to be
   * adopted at all). The RB must NOT be registered (an unparseable announcement cannot be voted on
   * regardless), but the failure must be audible.
   */
  @Test
  void malformedAnnouncementIsLoggedNotSilentlyDropped() {
    LeiosProducerService svc = producer();
    LeiosAnnouncementBlockSink sink = sinkFor(svc);
    byte[] notAnArray = new CborWriter().writeUInt(7).toByteArray(); // wrong CBOR shape entirely
    SyntheticLeiosBlocks.Built block =
        SyntheticLeiosBlocks.v2Block(1, 500L, null, notAnArray, false, null, List.of());

    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    try {
      System.setErr(new PrintStream(errBuf, true));
      sink.applyBlock(new LedgerPoint(500L, block.headerHash()), block.block());
    } finally {
      System.setErr(savedErr);
    }

    assertEquals(
        0, svc.rbAnnouncementsObserved(), "an undecodable announcement must not be registered");
    String log = errBuf.toString();
    assertTrue(!log.isBlank(), "the decode failure must be logged, not silently dropped");
    assertTrue(log.contains("500"), "the slot must be named so the failure can be correlated:\n" + log);
  }

  /**
   * (+) The correct case, pinned alongside the regression: a well-formed announcement is still
   * registered exactly as before, and — since nothing failed — nothing is logged.
   */
  @Test
  void wellFormedAnnouncementIsRegisteredAndSilent() {
    LeiosProducerService svc = producer();
    LeiosAnnouncementBlockSink sink = sinkFor(svc);
    byte[] ebHash = pool(0x20); // any 28+ byte filler works as a stand-in 32-byte hash for the test
    byte[] announcement = SyntheticLeiosBlocks.announcement(java.util.Arrays.copyOf(ebHash, 32), 4096);
    SyntheticLeiosBlocks.Built block =
        SyntheticLeiosBlocks.v2Block(1, 700L, null, announcement, false, null, List.of());

    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    try {
      System.setErr(new PrintStream(errBuf, true));
      sink.applyBlock(new LedgerPoint(700L, block.headerHash()), block.block());
    } finally {
      System.setErr(savedErr);
    }

    assertEquals(1, svc.rbAnnouncementsObserved(), "a well-formed announcement is registered");
    assertTrue(errBuf.toString().isBlank(), "a clean observation must not log anything");
  }
}
