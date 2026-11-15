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
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * Regression — the 2026-08-28 magic-164 <b>orphan run</b> (RCA {@code
 * scratchpad/leios-orphan-run.md}): the producer's mempool held a residue of transactions already
 * mined on the canonical chain — invisible to bean's diverged ledger view, so every revalidate kept
 * them — and every non-empty body re-carried them via orphan → {@code reAdmitDrainedAbove} →
 * re-forge. The network refused 17/17 residue-carrying blocks over 8.5 h while adopting 5/5
 * residue-free ones, and nothing alarmed. Two defects: no poison containment, no self-detection.
 *
 * <p>This regression pins the forge-body pipeline halves of the fix:
 *
 * <ul>
 *   <li><b>(−) the defect, preserved by default:</b> with no bench wired (the {@code
 *       -Dcardano.bean.forge.poisonBench} flag OFF), refused riders are packed into every
 *       subsequent body indefinitely — byte-for-byte the pre-fix behaviour;
 *   <li><b>(+) the containment, opt-in:</b> with the bench wired, riders struck by two
 *       refusal-shaped orphans leave the body; clean transactions still forge (clean subset beats
 *       empty); an all-benched pool degrades to the EMPTY body — never a skipped slot (the {@code
 *       emptyOnUnreconciled} liveness ordering, commit {@code 14ea70598}); and an expired bench
 *       retries automatically (a quarantine that never releases is its own trap).
 * </ul>
 */
final class Regression_leios_orphan_run_forge_poison_bench {

  private static final HexFormat HEX = HexFormat.of();

  // ── (−) the defect: the default pipeline re-forges refused riders indefinitely ────────────────

  @Test
  void withoutTheBench_refusedRidersAreReforgedForever() {
    byte[] poisoned = simpleTx(filled(32, 0x11));
    Mempool mempool = mempoolWith(poisoned);
    LongFunction<List<RawTx>> forge = supplier(mempool, null);

    for (long slot = 1000; slot < 1010; slot++) {
      assertEquals(
          1,
          forge.apply(slot).size(),
          "default (flag off): the residue rides every body — the pre-fix behaviour, deliberately"
              + " unchanged");
    }
  }

  // ── (+) the containment: benched riders leave the body, clean txs stay, empty is the floor ───

  @Test
  void benchedRidersAreExcluded_cleanTransactionsStillForge() {
    byte[] poisoned = simpleTx(filled(32, 0x21));
    byte[] clean = simpleTx(filled(32, 0x22));
    Mempool mempool = mempoolWith(poisoned, clean);
    Harness h = new Harness();
    LongFunction<List<RawTx>> forge = supplier(mempool, h.bench);

    // Two forged bodies carrying the poisoned tx, each replaced at the same height by a winner 30
    // slots later (refusal-shaped, like the incident's +10/+25/+36/+62 winners): two strikes ⇒
    // benched.
    h.refusalOrphan(100, 1000, txId(poisoned));
    h.refusalOrphan(101, 1040, txId(poisoned));

    List<RawTx> body = forge.apply(1080);
    assertEquals(1, body.size(), "the clean transaction still forges — clean subset beats empty");
    assertEquals(
        txIdHex(clean),
        HEX.formatHex(Blake2b.hash256(body.get(0).body())),
        "and the survivor is the clean tx, not the benched rider");
    assertEquals(
        2, mempool.size(), "the bench never drops from the mempool — it only filters OUR bodies");
  }

  @Test
  void anAllBenchedPoolDegradesToTheEmptyBody_neverNoBlock() {
    byte[] poisoned = simpleTx(filled(32, 0x31));
    Mempool mempool = mempoolWith(poisoned);
    Harness h = new Harness();
    LongFunction<List<RawTx>> forge = supplier(mempool, h.bench);

    h.refusalOrphan(200, 2000, txId(poisoned));
    h.refusalOrphan(201, 2040, txId(poisoned));

    assertTrue(
        forge.apply(2080).isEmpty(),
        "every held tx benched ⇒ the EMPTY body — a valid block on any tip, never a skipped slot");
  }

  @Test
  void anExpiredBenchRetriesTheRider() {
    byte[] poisoned = simpleTx(filled(32, 0x41));
    Mempool mempool = mempoolWith(poisoned);
    Harness h = new Harness();
    LongFunction<List<RawTx>> forge = supplier(mempool, h.bench);

    h.refusalOrphan(300, 3000, txId(poisoned));
    h.refusalOrphan(301, 3040, txId(poisoned));
    assertTrue(forge.apply(3080).isEmpty(), "benched now");

    long release = h.bench.benchedUntil(txId(poisoned));
    assertEquals(
        1,
        forge.apply(release).size(),
        "recovery is automatic: at the release slot the rider is retried");
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  /** A bench over a controllable local-canonical chain whose winners sit +30 slots past ours. */
  private static final class Harness {
    final Map<Long, Long> winnerSlotAt = new HashMap<>();
    final ForgePoisonBench bench =
        new ForgePoisonBench(
            n -> {
              Long s = winnerSlotAt.get(n);
              return s == null ? OptionalLong.empty() : OptionalLong.of(s);
            },
            line -> {});

    /** Forge a body carrying {@code txId} at {@code slot}, then a refusal-shaped ORPHANED. */
    void refusalOrphan(long blockNo, long slot, byte[] txId) {
      byte[] blockHash = filled(32, (int) blockNo);
      bench.onForged(blockNo, slot, blockHash, List.of(txId));
      winnerSlotAt.put(blockNo, slot + 30);
      bench.onVerdict(
          new ForgeAdoptionTracker.AdoptionVerdict(
              blockNo,
              slot,
              HEX.formatHex(blockHash),
              ForgeAdoptionTracker.Verdict.ORPHANED,
              0,
              3));
    }
  }

  private static LongFunction<List<RawTx>> supplier(Mempool mempool, ForgePoisonBench bench) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        null,
        new AtomicReference<>(List.of()),
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        bench);
  }

  private static String txIdHex(byte[] rawTx) {
    return HEX.formatHex(Blake2b.hash256(Mempool.Tx.decode(rawTx).rawBody()));
  }

  private static byte[] txId(byte[] rawTx) {
    return HEX.parseHex(txIdHex(rawTx));
  }

  private static Mempool mempoolWith(byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    List<Mempool.Tx> decoded = new ArrayList<>();
    for (byte[] raw : txs) {
      Mempool.Tx tx = Mempool.Tx.decode(raw);
      decoded.add(tx);
      for (Transaction.Input in : tx.transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (Mempool.Tx tx : decoded) {
      assertTrue(mempool.add(tx), "fixture: the mempool admits the candidate");
    }
    return mempool;
  }

  /** A minimal one-input, one-output, fee-only transaction spending {@code inputId}#0. */
  private static byte[] simpleTx(byte[] inputId) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
