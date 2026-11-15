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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * I6 model test — the at-cap <b>incremental shed</b> ({@link Mempool#setAtCapShedOldest}) as a pure
 * decision, checked against a deliberately slow, obviously-correct reference model (the {@link
 * MempoolPool01ModelTest} method, applied to the tx-COUNT cap instead of the byte budget).
 *
 * <p>The production path under test undoes exactly the victim closure's overlay contributions in
 * place (journaled for bit-for-bit restore on a rejected candidate) instead of rebuilding the
 * overlay from a scratch replay of the whole pool. The model recomputes everything from first
 * principles each step: the victim closure by transitive scan, the overlay as {@code replay(held)}.
 * After <em>every</em> randomized admit / remove / revalidate the two must agree on the admit
 * verdict, the held set (size, bytes, arrival order) and the working overlay ({@code working ==
 * replay(held)} probed through {@link Mempool#resolvesInWorking}) — so any unsoundness in the
 * incremental undo (a lingering evicted output, a lost tombstone, a mis-restored rejection)
 * surfaces as a divergence.
 *
 * <p>Tx universe: single-input / single-output, ada-only, exact conservation (fee 0), relayed-only
 * (the local-reserve policy cases live in {@code
 * Regression_at_cap_shed_oldest_is_bounded_and_incremental}), no withdrawals/certs/governance (the
 * pass-state abort likewise). The byte budget is far above the count cap so only the count-cap shed
 * engages.
 */
final class MempoolAtCapShedOldestModelTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long COIN = 1_000L;
  private static final int CAP = 4;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

  @Test
  void incrementalShedMatchesTheReferenceModelUnderRandomSequences() {
    for (long seed : new long[] {1L, 7L, 42L, 1234L, 99999L}) {
      runReferenceModelComparison(seed);
    }
  }

  private void runReferenceModelComparison(long seed) {
    Random rng = new Random(seed);

    Transaction.Input[] baseInputs = new Transaction.Input[6];
    for (int i = 0; i < baseInputs.length; i++) {
      baseInputs[i] = new Transaction.Input(filled(32, 0x0A + i), 0);
    }
    Map<Transaction.Input, UtxoEntry> base = baseWith(baseInputs);

    // Byte budget far above CAP txs so only the tx-count cap ever sheds.
    Mempool mempool = new Mempool(base, null, -1, 1 << 20);
    mempool.setMaxTxCount(CAP);
    mempool.setAtCapShedOldest(true);
    ShedOldestModel model = new ShedOldestModel(base.keySet(), CAP);

    List<byte[]> knownTxids = new ArrayList<>();
    Set<String> seenIds = new HashSet<>();
    List<Transaction.Input> probes = new ArrayList<>(base.keySet());
    int absentCounter = 0;

    for (int step = 0; step < 500; step++) {
      int roll = rng.nextInt(100);
      if (roll < 65) {
        // ADMIT — base-spend, chain-spend, or invalid (absent input).
        Transaction.Input in;
        int kind = rng.nextInt(3);
        if (kind == 0 || knownTxids.isEmpty()) {
          in = baseInputs[rng.nextInt(baseInputs.length)];
        } else if (kind == 1) {
          byte[] parent = knownTxids.get(rng.nextInt(knownTxids.size()));
          in = new Transaction.Input(parent, 0);
        } else {
          byte[] absent =
              Blake2b.hash256(("absent-" + (absentCounter++)).getBytes(StandardCharsets.UTF_8));
          in = new Transaction.Input(absent, 0);
        }
        byte[] cbor = stx(in);
        byte[] txid = txidOf(cbor);
        String idHex = HEX.formatHex(txid);
        if (seenIds.add(idHex)) {
          knownTxids.add(txid);
          probes.add(new Transaction.Input(txid, 0));
        }
        boolean implAccepted = mempool.admit(cbor, false) instanceof Mempool.Accepted;
        boolean modelAccepted = model.admit(idHex, txid, in);
        assertEquals(
            modelAccepted,
            implAccepted,
            "admit verdict divergence at seed=" + seed + " step=" + step + " id=" + idHex);
      } else if (roll < 82) {
        // REMOVE a random held tx (a confirmed tx draining out of the mempool).
        List<Mempool.Tx> held = mempool.snapshot();
        if (!held.isEmpty()) {
          byte[] rid = held.get(rng.nextInt(held.size())).transaction().txId();
          mempool.remove(List.of(rid));
          model.remove(HEX.formatHex(rid));
        }
      } else {
        // REVALIDATE against the (fixed) base — exercises the overlay rebuild + cascade drops.
        mempool.revalidate();
        model.revalidate();
      }
      assertStateMatches(mempool, model, probes, seed, step);
    }
  }

  private static void assertStateMatches(
      Mempool mempool, ShedOldestModel model, List<Transaction.Input> probes, long seed, int step) {
    String where = " (seed=" + seed + " step=" + step + ")";
    assertEquals(model.held.size(), mempool.size(), "size" + where);
    List<String> implOrder = new ArrayList<>();
    for (Mempool.Tx tx : mempool.snapshot()) {
      implOrder.add(HEX.formatHex(tx.transaction().txId()));
    }
    assertEquals(
        new ArrayList<>(model.held.keySet()), implOrder, "held ids + arrival order" + where);
    Set<Transaction.Input> expected = model.workingKeys();
    for (Transaction.Input in : probes) {
      assertEquals(
          expected.contains(in),
          mempool.resolvesInWorking(in),
          "working != replay(held) for input " + in + where);
    }
  }

  /**
   * The slow reference: each held tx spends one input and produces {@code Input(txid, 0)}; validity
   * is input-resolvability. At the count cap the admit decision is the documented I6 policy —
   * oldest root plus its full dependent closure (recomputed by transitive scan), the candidate
   * judged against the reduced replay, a rejection changing nothing.
   */
  private static final class ShedOldestModel {
    private final Set<Transaction.Input> base;
    private final int cap;
    final LinkedHashMap<String, ModelTx> held = new LinkedHashMap<>();

    private record ModelTx(byte[] txid, Transaction.Input in) {}

    ShedOldestModel(Set<Transaction.Input> base, int cap) {
      this.base = Set.copyOf(base);
      this.cap = cap;
    }

    /** replay(held) over the base: spend each held input, produce each held output. */
    Set<Transaction.Input> workingKeys() {
      return replay(held.keySet());
    }

    private Set<Transaction.Input> replay(Set<String> ids) {
      Set<Transaction.Input> w = new HashSet<>(base);
      for (Map.Entry<String, ModelTx> e : held.entrySet()) {
        if (ids.contains(e.getKey())) {
          w.remove(e.getValue().in());
          w.add(new Transaction.Input(e.getValue().txid(), 0));
        }
      }
      return w;
    }

    boolean admit(String idHex, byte[] txid, Transaction.Input in) {
      if (held.containsKey(idHex)) {
        return true; // idempotent accept
      }
      if (held.size() < cap) {
        if (workingKeys().contains(in)) {
          held.put(idHex, new ModelTx(txid, in));
          return true;
        }
        return false;
      }
      // At the cap: oldest roots plus their dependent closures until the candidate fits.
      LinkedHashSet<String> removal = new LinkedHashSet<>();
      while (held.size() - removal.size() + 1 > cap) {
        String root = null;
        for (String id : held.keySet()) {
          if (!removal.contains(id)) {
            root = id; // relayed-only universe: the oldest not already swept in
            break;
          }
        }
        if (root == null) {
          return false; // infeasible — unchanged
        }
        removal.addAll(closureOf(root));
      }
      // Candidate judged against the reduced replay; a rejection changes nothing.
      Set<String> survivors = new LinkedHashSet<>(held.keySet());
      survivors.removeAll(removal);
      if (!replay(survivors).contains(in)) {
        return false;
      }
      for (String id : removal) {
        held.remove(id);
      }
      held.put(idHex, new ModelTx(txid, in));
      return true;
    }

    /** {@code root} plus every held tx that transitively reads one of its outputs (slow scan). */
    private Set<String> closureOf(String root) {
      Set<String> out = new LinkedHashSet<>();
      out.add(root);
      Set<Transaction.Input> deadOutputs = new HashSet<>();
      deadOutputs.add(new Transaction.Input(held.get(root).txid(), 0));
      boolean changed = true;
      while (changed) {
        changed = false;
        for (Map.Entry<String, ModelTx> e : held.entrySet()) {
          if (!out.contains(e.getKey()) && deadOutputs.contains(e.getValue().in())) {
            out.add(e.getKey());
            deadOutputs.add(new Transaction.Input(e.getValue().txid(), 0));
            changed = true;
          }
        }
      }
      return out;
    }

    void remove(String idHex) {
      held.remove(idHex); // mirror Mempool.remove: no cascade until the next revalidate
    }

    void revalidate() {
      // Arrival-order replay; drop what no longer resolves (cascades within the pass).
      Set<Transaction.Input> w = new HashSet<>(base);
      List<String> drop = new ArrayList<>();
      for (Map.Entry<String, ModelTx> e : held.entrySet()) {
        ModelTx tx = e.getValue();
        if (w.contains(tx.in())) {
          w.remove(tx.in());
          w.add(new Transaction.Input(tx.txid(), 0));
        } else {
          drop.add(e.getKey());
        }
      }
      drop.forEach(held::remove);
    }
  }

  // ---- tx universe helpers (mirrors MempoolPool01ModelTest) -------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] stx(Transaction.Input input) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.noCredential()) // no-credential output — spendable with no witness
            .writeUInt(1)
            .writeUInt(COIN)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(NO_WITS)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, UtxoEntry.ofCoin(COIN));
    }
    return base;
  }
}
