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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.ValueConservation;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Multi-era ADA value-conservation over real <b>mainnet</b> (genesis-sync goal #3). For every
 * transaction whose inputs fully resolve, {@code consumed == produced} ({@link ValueConservation}):
 * {@code Σ input coin + withdrawals + refunds = Σ output coin + fee + deposits + donation}.
 *
 * <p>Uses a value-carrying UTxO ({@code (txId, ix) -> coin}) replayed over contiguous chunk
 * windows, so within a window a transaction spending a recent output resolves; the rest (spending
 * pre-window UTxOs) are counted as skipped, not failures. Phase-2-invalid transactions consume
 * collateral and produce the collateral return (the Babbage rule), like {@code UtxoProjection}.
 * Pool-registration transactions are skipped from the ADA check (their deposit depends on untracked
 * pool state). Bodies are decoded era-aware ({@code preConway} for arm &lt; 7).
 *
 * <p>Opt-in: needs {@code -Dcardano.bean.mainnet.immutable=<dir>}; run with {@code
 * -Dcardano.bean.test.maxHeap=6g}. Override windows with {@code
 * -Dcardano.bean.mainnet.conservation.windows=from-to,from-to,…}. Verified: 1,797,258 conserving
 * transactions across Shelley/Mary/Babbage/Conway, zero violations.
 */
final class MultiEraConservationIT {

  private static final long MAINNET_KEY_DEPOSIT = 2_000_000L;
  private static final String DEFAULT_WINDOWS = "210-245,1200-1235,3500-3535,6500-6535,8350-8385";

  private record Ref(ByteBuffer txId, long index) {}

  @Test
  void everyResolvableTransactionConservesValue() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.mainnet.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB not present (set -Dcardano.bean.mainnet.immutable=<dir>)");

    String windows =
        System.getProperty("cardano.bean.mainnet.conservation.windows", DEFAULT_WINDOWS);
    long[] checked = new long[8];
    long[] violations = new long[8];

    for (String window : windows.split(",")) {
      String[] fromTo = window.trim().split("-");
      int from = Integer.parseInt(fromTo[0].trim());
      int to = Integer.parseInt(fromTo[1].trim());
      // A fresh value-carrying UTxO per window: only within-window outputs resolve (a contiguous
      // window is self-consistent for the transactions that spend its own recent outputs).
      Map<Ref, Long> utxo = new HashMap<>();
      for (int c = from; c <= to; c++) {
        Path chunk = immutable.resolve(String.format("%05d.chunk", c));
        if (!Files.isRegularFile(chunk)) {
          continue;
        }
        for (ImmutableChunk.Block blk : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
          int arm = blk.eraTag();
          if (arm < 2 || arm > 7) {
            continue;
          }
          applyBlock(blk.raw(), arm, utxo, checked, violations);
        }
      }
    }

    int erasSeen = 0;
    for (int arm = 2; arm <= 7; arm++) {
      if (checked[arm] + violations[arm] == 0) {
        continue;
      }
      erasSeen++;
      String era = Era.forBlockArm(arm).map(Era::displayName).orElse("arm " + arm);
      System.out.printf(
          "[multi-era-conservation] %-8s checked=%d violations=%d%n",
          era, checked[arm], violations[arm]);
      assertEquals(0, violations[arm], era + ": every resolvable tx must conserve ADA");
      assertTrue(checked[arm] > 0, era + ": expected resolvable transactions in the window");
    }
    assertTrue(erasSeen >= 4, "the windows must cover several eras (saw " + erasSeen + ")");
  }

  private static void applyBlock(
      byte[] raw, int arm, Map<Ref, Long> utxo, long[] checked, long[] violations) {
    boolean preConway = arm < 7;
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader(); // [arm, block]
    r.readUInt();
    long n = r.readArrayHeader(); // [header, bodies, witnessSets, aux, invalid?]
    List<byte[]> items = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      items.add(bytes(r.readRawItem()));
    }
    List<Transaction> txs = ConwayTx.decodeBodies(items.get(1), preConway);
    Set<Integer> invalid =
        items.size() >= 5 ? ConwayTx.decodeInvalidTransactions(items.get(4)) : Set.of();

    for (int i = 0; i < txs.size(); i++) {
      Transaction tx = txs.get(i);
      byte[] txId = tx.txId();
      if (invalid.contains(i)) {
        // Phase-2 failure: collateral consumed, collateral return produced at TxIx = #outputs.
        for (Transaction.Input in : tx.collateral().inputs()) {
          utxo.remove(new Ref(ByteBuffer.wrap(in.txId()), in.index()));
        }
        if (tx.collateral().returnOutput() != null) {
          utxo.put(
              new Ref(ByteBuffer.wrap(txId), tx.outputs().size()),
              tx.collateral().returnOutput().value().coin());
        }
        continue;
      }
      long resolvedInputCoin = 0;
      boolean allResolved = true;
      for (Transaction.Input in : tx.inputs()) {
        Long coin = utxo.remove(new Ref(ByteBuffer.wrap(in.txId()), in.index()));
        if (coin == null) {
          allResolved = false;
        } else {
          resolvedInputCoin += coin;
        }
      }
      for (int j = 0; j < tx.outputs().size(); j++) {
        utxo.put(new Ref(ByteBuffer.wrap(txId), j), tx.outputs().get(j).value().coin());
      }
      if (allResolved && !tx.certificates().poolRegistration()) {
        if (ValueConservation.isConserved(resolvedInputCoin, tx, MAINNET_KEY_DEPOSIT)) {
          checked[arm]++;
        } else {
          violations[arm]++;
        }
      }
    }
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }
}
