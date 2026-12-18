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

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PqGenesis;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.node.pq.PqNodeGate;
import com.zw3rk.bean.node.pq.PqPoolKeys;
import com.zw3rk.bean.node.pq.PqProducerRegistry;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The PQ per-slot forge loop end to end over a temp ChainDb: with f = 1 every slot leads, so
 * {@code onSlot} must append the forged block on the tip, announce it, and feed the local
 * adoption sink; with σ = 0 it must append nothing. Regression cover for the loop's store call
 * ({@code addBlockTimed} timed-array form) and its {@code Forged} accessors ({@code kesPeriod} /
 * {@code reuseIntroduced}), which previously named APIs that do not exist and failed to compile.
 */
final class PqForgeLoopTest {

  private static byte[] seed32(byte fill) {
    byte[] s = new byte[32];
    Arrays.fill(s, fill);
    return s;
  }

  private static final byte[] VRF_PARAMS_SEED = seed32((byte) 0x51);
  private static final byte[] EPOCH_NONCE = seed32((byte) 0x07);
  private static final long SLOTS_PER_KES_PERIOD = 3;

  private static Path poolDir;
  private static PqConfig config;

  @BeforeAll
  static void fixture() throws Exception {
    String genesisJson =
        "{\"networkMagic\": 4242, \"pqCrypto\": {\"enabled\": true, \"vrfParamsSeed\": \""
            + HexFormat.of().formatHex(VRF_PARAMS_SEED)
            + "\", \"kes\": \"sum6-fn-dsa-512\", \"opcertReuse\": true,"
            + " \"leiosVotes\": \"fn-dsa-512\"}}";
    config = PqGenesis.parse(genesisJson).config();
    PqNodeGate.install(PqGenesis.parse(genesisJson));
    Path root = Files.createTempDirectory("pq-forge-loop-");
    poolDir = Files.createDirectories(root.resolve("pool"));
    PqWalletKeys.SigSkey coldKey =
        PqWalletKeys.sigKey(PqAlgId.ML_DSA_65, PqWalletKeys.KIND_COLD, seed32((byte) 0x13));
    PqWalletKeys.writeLavKeyFiles(
        poolDir.resolve("vrf.skey"),
        poolDir.resolve("vrf.vkey"),
        seed32((byte) 0x33),
        VRF_PARAMS_SEED);
    PqSum6Kes kes = PqWalletKeys.kesKey(PqAlgId.SUM6_KES_FN_DSA_512, seed32((byte) 0x22));
    PqWalletKeys.writeKesKeyFiles(
        poolDir.resolve(PqPoolKeys.KES_SKEY), poolDir.resolve(PqPoolKeys.KES_VKEY), kes);
    PqWalletKeys.OpCertIssued opcert = PqWalletKeys.issueOpCert(coldKey, kes.publicKey(), 0, 0);
    PqWalletKeys.writeEnvelope(
        poolDir.resolve(PqPoolKeys.OPCERT),
        "NodeOperationalCertificate",
        "Node Operational Certificate",
        opcert.certCbor());
  }

  @AfterAll
  static void resetGate() {
    PqNodeGate.reset();
    PqProducerRegistry.clear();
  }

  private PqForgeLoop loop(
      ChainDb chainDb, Ratio sigma, BlockSink sink, PendingHeaderBuffer announce) {
    PqPoolKeys keys = null;
    try {
      keys = PqPoolKeys.loadFrom(poolDir, config);
    } catch (java.io.IOException e) {
      throw new AssertionError(e);
    }
    PqProducerRegistry.clear();
    var pool = PqProducerRegistry.register(keys, SLOTS_PER_KES_PERIOD);
    return new PqForgeLoop(
        List.of(pool),
        chainDb,
        null,
        new SlotClock(Instant.EPOCH, Duration.ofSeconds(1)),
        EpochSchedule.fromGenesis(300),
        epoch -> EPOCH_NONCE,
        p -> epoch -> sigma,
        Ratio.ONE,
        12,
        0,
        announce,
        sink,
        null,
        null,
        () -> true,
        200_000);
  }

  @Test
  void forgesAndAppendsOnLeaderSlotsAndSkipsWhenStakeIsZero() throws Exception {
    Path dir = Files.createTempDirectory("pq-forge-db-");
    AtomicInteger adopted = new AtomicInteger();
    BlockSink sink =
        new BlockSink() {
          @Override
          public void applyBlock(
              com.zw3rk.bean.ledger.conway.LedgerPoint point, byte[] rawBlock) {
            adopted.incrementAndGet();
          }

          @Override
          public void rollbackTo(com.zw3rk.bean.ledger.conway.LedgerPoint point) {}
        };
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      // σ = 0: never leader, nothing appended.
      PqForgeLoop never = loop(chainDb, Ratio.ZERO, sink, new PendingHeaderBuffer());
      never.onSlot(0);
      assertTrue(chainDb.tip().isEmpty(), "zero-stake pool must not forge");

      // f = 1: every slot leads — two slots append blocks 0 and 1 on the tip.
      PqForgeLoop loop = loop(chainDb, Ratio.of(1, 2), sink, new PendingHeaderBuffer());
      loop.onSlot(0);
      var tip0 = chainDb.tip().orElseThrow();
      assertEquals(0, tip0.blockNo());
      assertEquals(0, tip0.slotNo());
      loop.onSlot(1);
      var tip1 = chainDb.tip().orElseThrow();
      assertEquals(1, tip1.blockNo());
      assertEquals(1, tip1.slotNo());
      assertEquals(2, adopted.get(), "each forged block feeds the local adoption sink");
    }
  }

  private static Mempool.Tx syntheticTx(int bodyPayloadBytes, byte fill) {
    // Valid CBOR byte string of exact length so blockTransaction embeds it cleanly.
    byte[] rawBody = new byte[bodyPayloadBytes];
    Arrays.fill(rawBody, fill);
    byte[] rawWitness = new byte[] {(byte) 0xa0}; // empty CBOR map
    return new Mempool.Tx(
        null, null, rawBody, rawWitness, null, null, true, rawBody.length + rawWitness.length, null, List.of(), null);
  }

  @Test
  void assembleBodyCapsByCumulativeBytesNotTxCount() {
    List<Mempool.Tx> fiveTxs =
        List.of(
            syntheticTx(300, (byte) 1),
            syntheticTx(300, (byte) 2),
            syntheticTx(300, (byte) 3),
            syntheticTx(300, (byte) 4),
            syntheticTx(300, (byte) 5));

    // (+) Positive: generous budget includes all 5 transactions within maxBodyBytes.
    PqForgeLoop.AssembledBody allFit = PqForgeLoop.assembleBody(fiveTxs, 4096);
    assertEquals(5, allFit.carriedTxIds().size(), "all 5 txs fit within 4096-byte cap");
    assertTrue(allFit.nonSegBody().length <= 4096, "assembled body stays within cap");

    // (-) Regression / boundary: 800-byte cap fits only 2 × ~304B txs; the old tx-count bug
    // (wholeTxs.size() + whole.length > maxBodyBytes) would have packed all 5 (~1520B > 800B).
    PqForgeLoop.AssembledBody capped = PqForgeLoop.assembleBody(fiveTxs, 800);
    assertEquals(2, capped.carriedTxIds().size(), "must stop at cumulative byte cap (2 txs)");
    assertTrue(
        capped.nonSegBody().length <= 800,
        "assembled body (" + capped.nonSegBody().length + "B) must not exceed 800B cap");

    // (-) Negative: a single tx larger than maxBodyBytes yields an empty body (0 txs).
    PqForgeLoop.AssembledBody tooBig = PqForgeLoop.assembleBody(fiveTxs, 200);
    assertEquals(0, tooBig.carriedTxIds().size(), "oversized single tx must not be included");
    assertTrue(tooBig.nonSegBody().length <= 200);
  }
}
