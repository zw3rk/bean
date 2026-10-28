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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * MEASUREMENT harness (no assertions on speed): where does the live forge spend its body-build time
 * under a full 10,000-tx mempool? Drives the exact production body path — {@link
 * ProducerWiring#productionForgeBodySupplier} — plus the EB overflow preparation ({@link
 * LeiosProducerService#reserveOverflowAnnouncement}) and the non-segregated body assembly + hash
 * {@code ForgeLoop} performs, on a W42 Dijkstra forge.
 *
 * <p>Skipped unless {@code BEAN_FORGE_PROFILE=1}. Not part of any gate. Run (bounded):
 *
 * <pre>
 *   BEAN_FORGE_PROFILE=1 BEAN_FORGE_PROFILE_N=60 \
 *   JAVA_TOOL_OPTIONS="-XX:StartFlightRecording=filename=/tmp/forge-body.jfr,settings=profile" \
 *   timeout 1800 nix develop -c gradle :node-app:test \
 *     --tests com.zw3rk.bean.node.ForgeBodyProfileBench -i
 * </pre>
 *
 * Output: per-phase p50/p90/max in ms ({@code [forge-profile]} lines). Env knobs: {@code
 * BEAN_FORGE_PROFILE_TXS} (default 10000), {@code _N} measured iterations (default 40), {@code
 * _WARMUP} (default 15), {@code _SIZE_EB} (EB reference bytes, default 312000 to land near the live
 * 8527 refs). Top frames: {@code jfr print --events jdk.ExecutionSample} on the recording. The
 * phase breakdown re-calls the same package-private helpers in the supplier's order; the {@code
 * supplier (whole)} row is the production closure itself and is the number to compare with the live
 * {@code body_build_ms}.
 */
@Tag("bench")
final class ForgeBodyProfileBench {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000;
  private static final ProtocolParams PPARAMS = new ProtocolParams(44, 155_381);
  private static final long SLOT = 865_863L;

  private static int env(String k, int d) {
    String v = System.getenv("BEAN_FORGE_PROFILE" + k);
    return v == null ? d : Integer.parseInt(v);
  }

  @Test
  void profile() throws Exception {
    assumeTrue("1".equals(System.getenv("BEAN_FORGE_PROFILE")), "set BEAN_FORGE_PROFILE=1");
    final int txs = env("_TXS", 10_000);
    final int n = env("_N", 40);
    final int warm = env("_WARMUP", 15);
    final long sizeEb = env("_SIZE_EB", 312_000);

    Path dir = Files.createTempDirectory("bean-forge-profile");
    try (LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      byte[] vkey = Ed25519.derivePublicKey(SEED);
      byte[] addr = enterprise(Blake2b.hash224(vkey));
      for (int i = 0; i < txs; i++) {
        store.put(inputTxId(i), 0, txOut(addr, INPUT_COIN), 5);
      }
      store.flush(5);
      Map<Transaction.Input, UtxoEntry> base = viewOf(LedgerHandle.base(store));

      byte[][] raw = new byte[txs][];
      long bytes = 0;
      for (int i = 0; i < txs; i++) {
        raw[i] = spendTx(i, vkey, addr);
        bytes += raw[i].length;
      }
      Mempool mempool = new Mempool(base, PPARAMS, -1, 1L << 28);
      for (byte[] t : raw) {
        if (!(mempool.admit(t) instanceof Mempool.Accepted)) {
          throw new IllegalStateException("fixture tx refused");
        }
      }
      System.out.printf(
          "[forge-profile] fixture: %d txs held, avg %d B/tx%n", mempool.size(), bytes / txs);

      byte[] pool = new byte[28];
      for (int i = 0; i < 28; i++) {
        pool[i] = (byte) (1 + i);
      }
      LeiosParams params = new LeiosParams(1, 4, 40, 90_000, sizeEb, 12_000_000, 1, 1, 3, 4);
      LeiosProducerService leios =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
                  LeiosTestStake.operators(List.of(pool)),
                  List.of(pool),
                  params,
                  mempool,
                  new LeiosProducerStore())
              .orElseThrow();
      // Arm W42 only after the committee is built (it derives under the prototype in force); the
      // forge generation, body format and EB caps all read LeiosPrototype.active() per call.
      LeiosPrototype.arm(LeiosPrototype.W42);
      leios.enableDemoWire();
      leios.setDemoWireGeneration(WireGeneration.W42);

      BlockPacker.Limits limits = new BlockPacker.Limits(90_112, 62_000_000L, 20_000_000_000L);
      int major = Era.DIJKSTRA.protocolMajorLow();
      AtomicReference<List<Mempool.Tx>> captured = new AtomicReference<>(List.of());
      ForgeTelemetrySink quiet = r -> {};
      var supplier =
          ProducerWiring.productionForgeBodySupplier(
              mempool,
              new AtomicBoolean(),
              () -> limits,
              () -> major,
              null,
              leios::isTransactionReserved,
              captured,
              new AtomicReference<>(quiet));

      Timings t = new Timings();
      for (int it = 0; it < warm + n; it++) {
        boolean measure = it >= warm;
        long slot = SLOT + it;

        // (A) the production supplier, whole: snapshot + filters + pack + recheck + overflow split.
        long a0 = System.nanoTime();
        List<RawTx> body = supplier.apply(slot);
        long a1 = System.nanoTime();
        List<Mempool.Tx> overflow = captured.get();

        // (B) the same helpers, phase by phase, in the supplier's order (a replica for the split).
        long b0 = System.nanoTime();
        List<Mempool.Tx> held = mempool.forgeSnapshot();
        long b1 = System.nanoTime();
        Mempool.ForgeValidationState ps = mempool.forgeValidationState(slot);
        long b2 = System.nanoTime();
        List<Mempool.Tx> cands =
            held.stream()
                .filter(x -> !leios.isTransactionReserved(x.transaction().txId(), slot))
                .toList();
        long b3 = System.nanoTime();
        cands = ProducerWiring.retainValidAtForgeSlot(cands, slot, quiet);
        long b4 = System.nanoTime();
        cands = ProducerWiring.retainWithinRefScriptBudget(cands, major, ps, slot, quiet);
        long b5 = System.nanoTime();
        BlockPacker.Packed<Mempool.Tx> packed =
            ProducerWiring.packMempoolSnapshotForForge(
                cands, limits, 0L, ProducerWiring.bodyFormatForForge(major));
        long b6 = System.nanoTime();
        List<Mempool.Tx> forgeable =
            Mempool.retainForgeable(held, packed.selected(), mempool.rewardAccountsView(), ps);
        long b7 = System.nanoTime();
        List<Mempool.Tx> ov = ProducerWiring.ebOverflowShare(cands, packed.selected());
        long b8 = System.nanoTime();
        assertEquals(forgeable.size(), packed.selected().size(), "recheck drops nothing");

        // (C) the EB: reserve (forgeFrom + closure + hash + publish + demo mirror + announcement).
        long c0 = System.nanoTime();
        Optional<ForgeLoop.LeiosAnnouncement> ann =
            leios.reserveOverflowAnnouncement(slot, overflow);
        long c1 = System.nanoTime();
        if (ann.isPresent()) {
          abortReservation(ann.get());
        }

        // (D) body assembly + hash exactly as ForgeLoop's v2 W42 branch.
        long d0 = System.nanoTime();
        List<byte[]> whole = new ArrayList<>(body.size());
        for (RawTx tx : body) {
          whole.add(
              NonSegregatedBlockBody.blockTransaction(
                  tx.body(), tx.witnessSet(), tx.auxiliaryData(), tx.valid()));
        }
        byte[] nonSeg =
            NonSegregatedBlockBody.assembleW36(whole, Optional.empty(), Optional.empty());
        long d1 = System.nanoTime();
        byte[] bodyHash = Blake2b.hash256(nonSeg);
        long d2 = System.nanoTime();

        if (it == 0 || it == warm) {
          System.out.printf(
              "[forge-profile] it=%d packed=%d body=%dB overflow=%d (replica overflow=%d) eb=%s%n",
              it,
              body.size(),
              nonSeg.length,
              overflow.size(),
              ov.size(),
              ann.isPresent() ? "announced" : "none");
        }
        if (measure) {
          t.add("supplier (whole, production closure)", a1 - a0);
          t.add("  snapshot  mempool.forgeSnapshot", b1 - b0);
          t.add("  forgeValidationState(slot)", b2 - b1);
          t.add("  reserved-tx filter (stream)", b3 - b2);
          t.add("  retainValidAtForgeSlot", b4 - b3);
          t.add("  retainWithinRefScriptBudget", b5 - b4);
          t.add("  BlockPacker.pack (first pack)", b6 - b5);
          t.add("  Mempool.retainForgeable (recheck)", b7 - b6);
          t.add("  ebOverflowShare", b8 - b7);
          t.add("  replica sum (snapshot..overflow)", b8 - b0);
          t.add("EB reserveOverflowAnnouncement (whole)", c1 - c0);
          t.add("body assemble (blockTransaction+assembleW36)", d1 - d0);
          t.add("body hash (Blake2b.hash256)", d2 - d1);
          t.add("TOTAL supplier+EB+assemble+hash", (a1 - a0) + (c1 - c0) + (d2 - d0));
        }
        if (bodyHash.length != 32) {
          throw new AssertionError();
        }
      }
      t.print();
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  /**
   * Release the reservation so the next iteration can reserve the same txs again (abort is
   * private).
   */
  private static void abortReservation(ForgeLoop.LeiosAnnouncement a) throws Exception {
    var m = ForgeLoop.LeiosAnnouncement.class.getDeclaredMethod("abort");
    m.setAccessible(true);
    m.invoke(a);
  }

  // ── timing aggregation ──────────────────────────────────────────────────────────────────────

  private static final class Timings {
    private final java.util.LinkedHashMap<String, List<Long>> rows =
        new java.util.LinkedHashMap<>();

    void add(String k, long nanos) {
      rows.computeIfAbsent(k, x -> new ArrayList<>()).add(nanos);
    }

    void print() {
      System.out.printf(
          "[forge-profile] %-52s %9s %9s %9s %9s%n", "phase", "p50 ms", "p90 ms", "max ms", "n");
      rows.forEach(
          (k, v) -> {
            long[] s = v.stream().mapToLong(Long::longValue).sorted().toArray();
            int p90 = (int) Math.min(s.length - 1, Math.ceil(s.length * 0.9) - 1);
            System.out.printf(
                "[forge-profile] %-52s %9.2f %9.2f %9.2f %9d%n",
                k, ms(s[s.length / 2]), ms(s[p90]), ms(s[s.length - 1]), s.length);
          });
    }

    private static double ms(long nanos) {
      return nanos / 1e6;
    }
  }

  // ── fixture builders (mirrors benchmark/MempoolBenchFixture) ─────────────────────────────────

  private static byte[] spendTx(int index, byte[] vkey, byte[] addr) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId(index))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(2) // payment + change: ~236 B/tx with the vkey witness, as the flood
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(INPUT_COIN - FEE - 2_000_000)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(2)
            .writeUInt(FEE)
            .toByteArray();
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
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

  private static Map<Transaction.Input, UtxoEntry> viewOf(LedgerHandle handle) {
    return new AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        return key instanceof Transaction.Input in
            ? handle.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry).orElse(null)
            : null;
      }

      @Override
      public boolean containsKey(Object key) {
        return get(key) != null;
      }

      @Override
      public int size() {
        return Integer.MAX_VALUE >> 1;
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("lookup-only ledger-handle view");
      }
    };
  }

  private static byte[] enterprise(byte[] keyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(keyHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] inputTxId(int i) {
    byte[] t = new byte[32];
    long x = i * 0x9E3779B97F4A7C15L + 0x123456789L;
    for (int b = 0; b < 32; b++) {
      x ^= (x >>> 30);
      x *= 0xBF58476D1CE4E5B9L;
      x ^= (x >>> 27);
      t[b] = (byte) x;
    }
    return t;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
