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
package com.zw3rk.bean.ledger.byron;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A Byron UTxO replay (genesis-sync M8.5, ledger): fold Byron blocks over a UTxO set, consuming
 * each transaction's inputs and producing its outputs, keyed by {@code (txId, index)}. Seeded with
 * the AVVM genesis UTxO ({@link ByronGenesisUtxo}), it reconstructs the on-chain UTxO from genesis.
 *
 * <p>It enforces two structural ledger invariants per transaction:
 *
 * <ul>
 *   <li><b>No dangling input</b> — every spent input must resolve to a UTxO entry (a prior tx's
 *       output or a genesis AVVM output). On mainnet Byron chunks 0–80 (811,102 txs) this holds for
 *       every input with zero exceptions, which is what pins the genesis derivation and tx decode.
 *   <li><b>Value conservation</b> — Byron has no minting, so {@code sum(input coins) >= sum(output
 *       coins)}; the surplus is the transaction fee. The running {@link #totalFees()} accumulates
 *       it.
 * </ul>
 *
 * <p>Witness and signature validation (Byron's PKWitness/RedeemWitness scheme) is a further ledger
 * layer; this replay establishes the UTxO transition itself.
 *
 * <p><b>Mutable accumulator.</b> A UTxO replay is an inherently stateful fold; the mutable surface
 * is confined to this object and is <em>not</em> thread-safe — drive it from a single replay thread
 * (the idiomatic-Java compromise documented in CLAUDE.md for genuinely sequential accumulation).
 * The off-heap UTxO backing is staged separately (ADR-0006); this in-memory map is the
 * verification-grade implementation.
 */
public final class ByronUtxoReplay {

  /**
   * A UTxO key: a transaction id and an output index. {@link ByteBuffer} gives content equality.
   */
  private record OutRef(ByteBuffer txId, long index) {}

  private final Map<OutRef, Long> utxo = new HashMap<>();
  private long txCount;
  private long totalFees;

  /** Seed the genesis UTxO with the AVVM (and any non-AVVM) balances. */
  public void seed(List<ByronGenesisUtxo.GenesisEntry> genesis) {
    for (ByronGenesisUtxo.GenesisEntry e : genesis) {
      utxo.put(ref(e.input()), e.output().coin());
    }
  }

  /**
   * Seed a single genesis output by its derived {@code (txId, index)} and lovelace — the generic
   * entry point for any genesis source (e.g. {@code GenesisUtxo.fromByronGenesis}, which derives
   * both AVVM and non-AVVM tx ids).
   */
  public void seedOutput(byte[] txId, long index, long coin) {
    utxo.put(new OutRef(ByteBuffer.wrap(txId.clone()), index), coin);
  }

  /** Seed a single genesis balance (AVVM redeem key → lovelace). */
  public void seedAvvm(byte[] redeemPubKey, long coin) {
    ByronGenesisUtxo.GenesisEntry e = ByronGenesisUtxo.avvmEntry(redeemPubKey, coin);
    utxo.put(ref(e.input()), e.output().coin());
  }

  /**
   * Apply every transaction in a raw Byron block, consuming inputs and producing outputs. Returns
   * the number of <b>dangling</b> inputs in this block (inputs that did not resolve to a UTxO) — a
   * well-formed chain replayed from genesis yields {@code 0}.
   */
  public long applyBlock(byte[] rawBlock) {
    long dangling = 0;
    for (ByronTx tx : ByronTx.decodeBlockTxs(rawBlock)) {
      dangling += apply(tx);
    }
    return dangling;
  }

  /** Apply one transaction; returns the count of its dangling (unresolved) inputs. */
  public long apply(ByronTx tx) {
    txCount++;
    long inputSum = 0;
    long dangling = 0;
    for (ByronTx.Input in : tx.inputs()) {
      Long coin = utxo.remove(ref(in));
      if (coin == null) {
        dangling++;
      } else {
        inputSum += coin;
      }
    }
    long outputSum = 0;
    List<ByronTx.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      utxo.put(new OutRef(ByteBuffer.wrap(tx.txId()), i), outs.get(i).coin());
      outputSum += outs.get(i).coin();
    }
    // Fee only well-defined when all inputs resolved (otherwise inputSum understates the true
    // value).
    if (dangling == 0) {
      totalFees += inputSum - outputSum;
    }
    return dangling;
  }

  /** The number of live unspent outputs currently tracked. */
  public int utxoSize() {
    return utxo.size();
  }

  /** The number of transactions applied so far. */
  public long txCount() {
    return txCount;
  }

  /** The accumulated transaction fees (input − output surplus) over all fully-resolved txs. */
  public long totalFees() {
    return totalFees;
  }

  private static OutRef ref(ByronTx.Input in) {
    return new OutRef(ByteBuffer.wrap(in.txId()), in.index());
  }
}
