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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>R-REUSE3X — one reduced closure is ONE reuse event, however many fold sinks see it.</b>
 *
 * <p>{@code FullNodeMain} shares one {@link LeiosClosureDivergence} across the UTxO, σ and
 * governance fold sinks. Each sink keeps its own work-reuse set, so all three reduce the same
 * certified closure and all three reported it: {@link LeiosClosureDivergence#record} deduplicates
 * per certifying RB, but {@code reuseReduced} did not, and the {@code reuse-reduced=} status field
 * read three times the real count. The same held for a reconnect re-presenting the CertRB.
 */
final class Regression_reuse_counters_count_once_per_certrb {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] GENESIS_TXID = filled(32, 0xAB);

  private static final long START = 1_170_000;
  private static final long FEE = 170_000;

  private static final long EB_K_ANNOUNCE = 100;
  private static final long EB_K_CERT = 111;
  private static final long EB_K1_ANNOUNCE = 130;
  private static final long EB_K1_CERT = 141;

  private static final byte[] EB_K_HASH = filled(32, 0x0E);
  private static final byte[] EB_K1_HASH = filled(32, 0x1E);

  @Test
  void threeFoldSinksSharingOneRecordCountOneReduction(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LeiosClosureDivergence shared = new LeiosClosureDivergence();
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      byte[] t2 = spend(txId(t1), 0, START - FEE, FEE);
      byte[] t3 = spend(txId(t2), 0, START - 2 * FEE, FEE);
      // UTxO, σ and governance: three sinks, three reuse sets, ONE shared fault record.
      List<LiveFold> folds = new ArrayList<>();
      List<EbFoldingBlockSink> sinks = new ArrayList<>();
      for (int i = 0; i < 3; i++) {
        LiveFold fold = new LiveFold(LedgerHandle.base(store));
        folds.add(fold);
        sinks.add(sink(fold, shared, List.of(t1, t2), List.of(t2, t3)));
      }

      for (EbFoldingBlockSink s : sinks) {
        applyEb(s, EB_K_ANNOUNCE, EB_K_CERT, EB_K_HASH, 1);
        applyEb(s, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH, 3);
      }

      for (LiveFold fold : folds) {
        assertEquals(1, fold.folds.get(1).size(), "every sink still reduced EB k+1 to T3");
      }
      assertEquals(1, shared.reuseReducedClosures(), "one CertRB's closure was reduced once");
      assertEquals(1, shared.reuseSkippedReferences(), "…by exactly one reference");
      assertTrue(
          shared.statusLine().contains("reuse-reduced=1 reuse-skipped-refs=1"),
          "the status line reads the real event count: " + shared.statusLine());
    }
  }

  // ---- scaffolding (mirrored from Regression_gateb_reref_across_ebs) ----------

  /** The live UTxO sink's behaviour: the 3-arg fold applies the closure it is handed. */
  private static final class LiveFold implements BlockSink {
    private LedgerHandle live;
    private final NavigableMap<Long, LedgerHandle> beforeBlock = new TreeMap<>();
    final List<List<byte[]>> folds = new ArrayList<>();

    LiveFold(LedgerHandle base) {
      this.live = base;
    }

    LedgerHandle live() {
      return live;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      beforeBlock.put(point.slot(), live);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      beforeBlock.put(point.slot(), live);
      folds.add(endorserBlockTxBodies);
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(point.slot());
      LedgerHandle work = live;
      for (byte[] tx : endorserBlockTxBodies) {
        try {
          work = applier.apply(work, tx);
        } catch (RuntimeException refused) {
          // The certificate wins: the fold applies what it can, exactly as production does.
        }
      }
      live = work;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      var above = beforeBlock.tailMap(point.slot(), false);
      if (!above.isEmpty()) {
        live = above.firstEntry().getValue();
        above.clear();
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  private static EbFoldingBlockSink sink(
      LiveFold fold, LeiosClosureDivergence divergence, List<byte[]> ebK, List<byte[]> ebK1) {
    EbFoldingBlockSink.ClosureResolver resolver =
        (slot, ebHash) -> {
          if (slot == EB_K_ANNOUNCE) {
            return Optional.of(ebK);
          }
          if (slot == EB_K1_ANNOUNCE) {
            return Optional.of(ebK1);
          }
          return Optional.empty();
        };
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(fold::live, LeiosEbValidatingGate.Mode.MONITOR);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            fold, resolver, null, 0, EbFoldingBlockSink.ClosureFetcher.NONE, gate);
    sink.setClosureDivergence(divergence);
    return sink;
  }

  private static void applyEb(
      EbFoldingBlockSink sink, long announceSlot, long certSlot, byte[] ebHash, long blockNo) {
    var announcer =
        SyntheticLeiosBlocks.v2Block(
            blockNo,
            announceSlot,
            filled(32, (int) blockNo),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(announceSlot, announcer.headerHash()), announcer.block());
    var certRb =
        SyntheticLeiosBlocks.v2Block(
            blockNo + 1,
            certSlot,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(certSlot, certRb.headerHash()), certRb.block());
  }

  private static byte[] txId(byte[] standaloneTx) {
    return Blake2b.hash256(
        com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(standaloneTx).rawBody());
  }

  private static byte[] spend(byte[] inTxId, long ix, long inCoin, long fee) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] rawBody = conwayShapedBody(inTxId, ix, addr, inCoin - fee, fee);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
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

  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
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

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
