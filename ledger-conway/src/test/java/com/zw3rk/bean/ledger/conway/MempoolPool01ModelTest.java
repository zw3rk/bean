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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * POOL-01 (finding A2) acceptance test — the mempool as a pure decision. A deliberately slow,
 * obviously-correct reference model of the mempool is driven in lock-step with the production
 * {@link Mempool} through randomized admit / remove / revalidate sequences; after <em>every</em>
 * step the two are asserted to agree on the admit verdict, the held set (size, bytes, arrival
 * order) and — the heart of POOL-01 — the <b>working overlay</b>: {@code working == replay(held)}
 * for every relevant input. Two POOL-01 hazards are additionally pinned directly: (i) an invalid
 * admission evicts nothing; (ii) an evicted parent's output does not linger in the overlay.
 *
 * <p>This lives in the {@code com.zw3rk.bean.ledger.conway} package (not {@code regression})
 * so it can use the package-private {@link Mempool#resolvesInWorking} seam that exposes the overlay
 * for the {@code working == replay(held)} invariant. The behavioural black-box regressions are in
 * {@code regression.Regression_pool01_evict_after_validate}.
 *
 * <p>Tx universe: single-input / single-output, ada-only, exact value conservation (fee 0),
 * spending a no-credential (Byron/bootstrap header {@code 0x80}) output so a child chains onto a
 * parent with no witness. Every standalone tx has the same byte length, so validity reduces to
 * input-resolvability and a byte budget is an integer multiple of that length. Full-validation mode
 * (a live base is present) drives the real {@code admit(byte[])} path.
 */
final class MempoolPool01ModelTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long COIN = 1_000L;
  private static final byte[] NO_WITS = new CborWriter().writeMapHeader(0).toByteArray();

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

  // ---- (ii) direct overlay check: an evicted parent's output does not linger --------------------

  @Test
  void anEvictedParentsOutputDoesNotLingerInTheWorkingOverlay() {
    Transaction.Input b0 = new Transaction.Input(filled(32, 0x0A), 0);
    Transaction.Input b1 = new Transaction.Input(filled(32, 0x0B), 0);
    byte[] parent = stx(b0);
    byte[] parentId = txidOf(parent);
    // One-tx budget; two independent base inputs so an UNRELATED valid tx can evict the parent.
    Mempool mempool = new Mempool(baseWith(b0, b1), null, -1, parent.length);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(parent));
    assertTrue(
        mempool.resolvesInWorking(new Transaction.Input(parentId, 0)),
        "the parent's output resolves while the parent is held");
    assertFalse(mempool.resolvesInWorking(b0), "b0 is spent by the held parent");

    byte[] other = stx(b1); // unrelated valid tx — evicts the (oldest) parent to fit
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(other));
    assertFalse(mempool.hasTx(parentId), "the oldest (parent) was evicted for the newer valid tx");

    // POOL-01 (ii): the evicted parent's produced output must NOT remain resolvable in the overlay.
    assertFalse(
        mempool.resolvesInWorking(new Transaction.Input(parentId, 0)),
        "an evicted parent's output must not linger in the working overlay");
    // ...and b0, which the evicted parent had spent, is available again once the overlay is
    // rebuilt.
    assertTrue(
        mempool.resolvesInWorking(b0), "the evicted parent's spent input is freed on rebuild");
  }

  // ---- (iii) reference-model equivalence + working == replay(held) after every sequence ---------

  @Test
  void optimizedMempoolMatchesTheReferenceModelUnderRandomSequences() {
    for (long seed : new long[] {1L, 7L, 42L, 1234L, 99999L}) {
      runReferenceModelComparison(seed);
    }
  }

  private void runReferenceModelComparison(long seed) {
    Random rng = new Random(seed);

    // Six independent base inputs; a byte budget that holds exactly three txs, so admits routinely
    // trigger capacity-pressure eviction — the POOL-01 surface.
    Transaction.Input[] baseInputs = new Transaction.Input[6];
    for (int i = 0; i < baseInputs.length; i++) {
      baseInputs[i] = new Transaction.Input(filled(32, 0x0A + i), 0);
    }
    long unit = stx(baseInputs[0]).length; // constant per-tx standalone length
    long budget = 3 * unit;
    Map<Transaction.Input, UtxoEntry> base = baseWith(baseInputs);

    Mempool mempool = new Mempool(base, null, -1, budget);
    MempoolModel model = new MempoolModel(base.keySet(), budget, unit);

    List<byte[]> knownTxids = new ArrayList<>();
    Set<String> seenIds = new HashSet<>();
    List<Transaction.Input> probes = new ArrayList<>(base.keySet());
    int absentCounter = 0;

    for (int step = 0; step < 400; step++) {
      int roll = rng.nextInt(100);
      if (roll < 60) {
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
        boolean implAccepted = mempool.admit(cbor) instanceof Mempool.Accepted;
        boolean modelAccepted = model.admit(idHex, txid, in);
        assertEquals(
            modelAccepted,
            implAccepted,
            "admit verdict divergence at seed=" + seed + " step=" + step + " id=" + idHex);
      } else if (roll < 80) {
        // REMOVE a random held tx (a confirmed tx draining out of the mempool).
        List<Mempool.Tx> held = mempool.snapshot();
        if (!held.isEmpty()) {
          byte[] rid = held.get(rng.nextInt(held.size())).transaction().txId();
          mempool.remove(List.of(rid));
          model.remove(HEX.formatHex(rid));
        }
      } else {
        // REVALIDATE against the (fixed) base — exercises the overlay rebuild.
        mempool.revalidate();
        model.revalidate();
      }
      assertStateMatches(mempool, model, probes, seed, step);
    }
  }

  /** The impl must match the model on every observable, and satisfy working == replay(held). */
  private static void assertStateMatches(
      Mempool mempool, MempoolModel model, List<Transaction.Input> probes, long seed, int step) {
    String where = " (seed=" + seed + " step=" + step + ")";
    assertEquals(model.held.size(), mempool.size(), "size" + where);
    assertEquals(model.bytes(), mempool.byteSize(), "byteSize" + where);

    List<String> implOrder = new ArrayList<>();
    for (Mempool.Tx tx : mempool.snapshot()) {
      implOrder.add(HEX.formatHex(tx.transaction().txId()));
    }
    assertEquals(
        new ArrayList<>(model.held.keySet()), implOrder, "held ids + arrival order" + where);

    // POOL-01 invariant (iii): the impl's working overlay is exactly a fresh replay of the held
    // set.
    Set<Transaction.Input> expected = model.workingKeys();
    for (Transaction.Input in : probes) {
      assertEquals(
          expected.contains(in),
          mempool.resolvesInWorking(in),
          "working != replay(held) for input " + in + where);
    }
  }

  /**
   * A deliberately simple, slow reference mempool over the same tx universe. Each held tx spends
   * one input and produces one output {@code Input(txid, 0)}; validity reduces to
   * input-resolvability (value conserves by construction). Mirrors the impl's admit decision
   * (validate-then-evict, pure over a snapshot), remove, and revalidate.
   */
  private static final class MempoolModel {
    private final Set<Transaction.Input> base;
    private final long maxBytes;
    private final long unit; // per-tx byte size (constant)
    private final LinkedHashMap<String, ModelTx> held = new LinkedHashMap<>();

    private record ModelTx(byte[] txid, Transaction.Input in) {}

    MempoolModel(Set<Transaction.Input> base, long maxBytes, long unit) {
      this.base = Set.copyOf(base);
      this.maxBytes = maxBytes;
      this.unit = unit;
    }

    long bytes() {
      return (long) held.size() * unit;
    }

    /** working overlay key set = replay(held) over the base (spend inputs, produce outputs). */
    Set<Transaction.Input> workingKeys() {
      Set<Transaction.Input> w = new HashSet<>(base);
      for (ModelTx tx : held.values()) {
        w.remove(tx.in());
        w.add(new Transaction.Input(tx.txid(), 0));
      }
      return w;
    }

    boolean admit(String idHex, byte[] txid, Transaction.Input in) {
      if (held.containsKey(idHex)) {
        return true; // idempotent accept — already held
      }
      ModelTx candidate = new ModelTx(txid, in);
      if (bytes() + unit <= maxBytes) {
        // Fits without eviction: valid iff its input resolves against the current overlay.
        if (workingKeys().contains(in)) {
          held.put(idHex, candidate);
          return true;
        }
        return false; // reject — no state change
      }
      if (unit > maxBytes) {
        return false; // the candidate alone exceeds the budget
      }
      // Choose the survivor suffix: evict the oldest until the rest plus the candidate fit.
      List<ModelTx> heldList = new ArrayList<>(held.values());
      long survivorBytes = bytes();
      int firstSurvivor = 0;
      while (firstSurvivor < heldList.size() && survivorBytes + unit > maxBytes) {
        survivorBytes -= unit;
        firstSurvivor++;
      }
      if (survivorBytes + unit > maxBytes) {
        return false;
      }
      // Replay the survivor suffix, cascade-dropping any orphaned by an evicted ancestor.
      Set<Transaction.Input> scratch = new HashSet<>(base);
      List<ModelTx> kept = new ArrayList<>();
      for (ModelTx s : heldList.subList(firstSurvivor, heldList.size())) {
        if (scratch.contains(s.in())) {
          scratch.remove(s.in());
          scratch.add(new Transaction.Input(s.txid(), 0));
          kept.add(s);
        }
      }
      if (!scratch.contains(in)) {
        return false; // candidate invalid against the survivor overlay — hard reject, no change
      }
      held.clear();
      for (ModelTx s : kept) {
        held.put(HEX.formatHex(s.txid()), s);
      }
      held.put(idHex, candidate);
      return true;
    }

    void remove(String idHex) {
      held.remove(idHex);
    }

    void revalidate() {
      Set<Transaction.Input> scratch = new HashSet<>(base);
      LinkedHashMap<String, ModelTx> kept = new LinkedHashMap<>();
      for (Map.Entry<String, ModelTx> e : held.entrySet()) {
        ModelTx tx = e.getValue();
        if (scratch.contains(tx.in())) {
          scratch.remove(tx.in());
          scratch.add(new Transaction.Input(tx.txid(), 0));
          kept.put(e.getKey(), tx);
        }
      }
      held.clear();
      held.putAll(kept);
    }
  }
}
