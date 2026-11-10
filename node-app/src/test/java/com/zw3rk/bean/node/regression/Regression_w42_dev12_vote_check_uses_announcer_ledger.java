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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import com.zw3rk.bean.node.leios.LeiosVoteClosureCheck;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W42-DEV-12. The post-deadline vote check was reading the selected tip. A ranking block adopted
 * after the vote tombstones an input the announcing RB still holds, and the check then refuses a
 * closure Haskell reapplied. The producer captures the selected fork while the tip is the
 * announcer and the sweep validates that handle.
 */
final class Regression_w42_dev12_vote_check_uses_announcer_ledger {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);
  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] GENESIS_TXID = filled(32, 0xAB);
  private static final byte[] EB_HASH = filled(32, 0x0E);
  private static final long ANNOUNCE = 100;
  private static final long START = 1_170_000;
  private static final long FEE = 170_000;

  @Test
  void announcerLedgerFoldsWhenTheLaterTipHasSpentTheInput(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] t1 = spend(List.of(ref(GENESIS_TXID, 0)), START, FEE);
      LedgerHandle announcer = LedgerHandle.base(store);
      LedgerHandle tip = new LedgerHandleTxApplier(ANNOUNCE).apply(announcer, t1);
      AtomicInteger reads = new AtomicInteger();
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(
              () -> {
                reads.incrementAndGet();
                return tip;
              },
              LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict pinned =
          gate.validateForVote(ANNOUNCE, EB_HASH, List.of(t1), announcer);

      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, pinned.decision());
      assertEquals(0, reads.get(), "the pinned announcer ledger must not read the tip");

      EbFoldingBlockSink.Verdict live = gate.validateForVote(ANNOUNCE, EB_HASH, List.of(t1));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, live.decision());
      assertEquals("entry=0/1 missing=1 checked=1 spent=1 never=0 live=0", live.detail());
      assertEquals(1, reads.get());

      EbFoldingBlockSink.Verdict fallback =
          gate.validateForVote(ANNOUNCE, EB_HASH, List.of(t1), null);
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, fallback.decision());
      assertEquals(2, reads.get(), "a null snapshot still reads the supplier");
    }
  }

  @Test
  void sweepPassesTheLedgerCapturedWhileTheTipWasTheAnnouncer(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      LedgerHandle announcer = LedgerHandle.base(store);
      LedgerHandle later = LedgerHandle.base(store);
      Harness h = new Harness();
      SnapshotCheck check = new SnapshotCheck(announcer);
      h.svc.setVoteClosureCheck(check);
      byte[] rbHash = rb(2);
      h.announceWithClosure(rbHash, 2000);
      h.tip = Optional.of(rbHash);

      h.svc.onVoteTick(2003);

      assertEquals(1, h.diffused.size(), "the in-window tick still casts");
      assertEquals(0, check.seen.size(), "MONITOR does not check at cast time");
      check.supply(later);
      h.svc.onVoteTick(2008);
      h.svc.awaitMonitorChecks(5_000); // ZD81: the check runs on its own worker

      assertTrue(!check.seen.isEmpty(), "the sweep checks once the window has closed");
      for (LedgerHandle seen : check.seen) {
        assertSame(announcer, seen, "the sweep must not re-read the tip");
      }
    }
  }

  /** One local pool. The tip is whatever the test stores. */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Harness() {
      List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(pool(40), 300));
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }
  }

  /**
   * The 3-argument check throws. The sweep has to use the 4-argument form and the handle captured
   * while the tip was the announcer, not whatever {@link #announcerLedger()} returns later.
   */
  private static final class SnapshotCheck implements LeiosVoteClosureCheck {
    private LedgerHandle supplied;
    final List<LedgerHandle> seen = new ArrayList<>();

    SnapshotCheck(LedgerHandle first) {
      this.supplied = first;
    }

    void supply(LedgerHandle next) {
      this.supplied = next;
    }

    @Override
    public Mode mode() {
      return Mode.MONITOR;
    }

    @Override
    public LedgerHandle announcerLedger() {
      return supplied;
    }

    @Override
    public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
      throw new IllegalStateException("vote check read the live tip");
    }

    @Override
    public Outcome check(
        long announceSlot, byte[] ebHash, List<byte[]> closure, LedgerHandle announcerLedger) {
      seen.add(announcerLedger);
      return Outcome.VALID_OUTCOME;
    }
  }

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  private record Ref(byte[] txId, long index) {}

  private static Ref ref(byte[] txId, long index) {
    return new Ref(txId, index);
  }

  /** A tx spending {@code inputs} back to SEED's own address, minus fee, signed by SEED. */
  private static byte[] spend(List<Ref> inputs, long inCoin, long fee) {
    byte[] addr = enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    byte[] rawBody = conwayShapedBody(inputs, addr, inCoin - fee, fee);
    return standaloneTx(
        rawBody,
        vkeyWitnessSet(
            Ed25519.derivePublicKey(SEED), Ed25519.sign(SEED, Blake2b.hash256(rawBody))));
  }

  private static LsmUtxoStore seededBase(Path dir) throws java.io.IOException {
    byte[] addr = enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    LsmUtxoStore s = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    s.put(GENESIS_TXID, 0, txOut(addr, START), 5);
    s.flush(5);
    return s;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayShapedBody(List<Ref> inputs, byte[] address, long coin, long fee) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(inputs.size());
    for (Ref in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] signature) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(signature)
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
