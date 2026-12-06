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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A Byron UTxO replay (genesis-sync M8.5, ledger): fold Byron blocks over a UTxO set, consuming
 * each transaction's inputs and producing its outputs, keyed by {@code (txId, index)}. Seeded with
 * the AVVM genesis UTxO ({@link ByronGenesisUtxo}), it reconstructs the on-chain UTxO from genesis.
 *
 * <p>It checks two structural ledger invariants per transaction, each reported as a <b>count</b> of
 * violations for the caller to assert on — the same convention as the multi-era replay's {@code
 * danglingInputs} / {@code conservationViolations} counters, and the reason a replay over a hostile
 * alternate history can keep folding to a full report instead of aborting on the first bad
 * transaction:
 *
 * <ul>
 *   <li><b>No dangling input</b> — every spent input must resolve to a UTxO entry (a prior tx's
 *       output or a genesis AVVM output). Returned by {@link #apply} / {@link #applyBlock}. On
 *       mainnet Byron chunks 0–80 (811,102 txs) this holds for every input with zero exceptions,
 *       which is what pins the genesis derivation and tx decode.
 *   <li><b>Value conservation</b> — Byron has no minting, so {@code sum(input coins) >= sum(output
 *       coins)}; the surplus is the transaction fee, accumulated into {@link #totalFees()}. A
 *       transaction that <em>creates</em> value is counted by {@link #conservationViolations()} and
 *       contributes no fee; {@link #conservationChecked()} counts the transactions the rule could
 *       be decided on (a dangling input leaves the input sum understated, so conservation is
 *       undecidable and only the dangling count is reported).
 * </ul>
 *
 * <p>Coin arithmetic is overflow-safe. A Byron coin is a CBOR {@code u64}, so a hostile value &ge;
 * 2<sup>63</sup> reaches this fold as a negative {@code long} and a plain {@code +} would wrap both
 * sums — turning a value-creating transaction into an apparently conserved one. Sums that leave the
 * representable range make the transaction a counted conservation violation instead (see {@link
 * CoinSum}); the entire Ada supply is 45 &times; 10<sup>15</sup> lovelace, three orders of
 * magnitude below 2<sup>63</sup>, so no chain-valid transaction can reach that range.
 *
 * <p>Witness and signature validation (Byron's PKWitness/RedeemWitness scheme) is a further ledger
 * layer; this replay establishes the UTxO transition itself.
 *
 * <p><b>Mutable accumulator.</b> A UTxO replay is an inherently stateful fold, so it is one of the
 * few places this codebase prefers mutation to a functional rebuild. The allowance comes with its
 * conditions, and both hold here: the mutable surface never escapes this object, and the object is
 * <em>not</em> thread-safe — drive it from a single replay thread. The off-heap UTxO backing is
 * staged separately (ADR-0006); this in-memory map is the verification-grade implementation.
 */
public final class ByronUtxoReplay {

  /**
   * A UTxO key: a transaction id and an output index, with a cached hash. Content equality over the
   * id bytes plus the index.
   */
  private static final class OutRef {
    final byte[] txId;
    final long index;
    final long coin;
    final int hash;

    OutRef(byte[] txId, int txIdHash, long index) {
      this(txId, txIdHash, index, 0L);
    }

    OutRef(byte[] txId, int txIdHash, long index, long coin) {
      this.txId = txId;
      this.index = index;
      this.coin = coin;
      this.hash = 31 * txIdHash + Long.hashCode(index);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof OutRef r && index == r.index && java.util.Arrays.equals(txId, r.txId);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * A running coin sum that never wraps. {@code representable} goes false — and stays false — as
   * soon as an added coin is outside {@code 0 .. 2^63-1} (a {@code u64} &ge; 2<sup>63</sup> arrives
   * as a negative {@code long}) or the addition would overflow, so a wrapped sum can never be
   * compared as if it were a real value.
   */
  private record CoinSum(long total, boolean representable) {

    static final CoinSum ZERO = new CoinSum(0, true);

    static final CoinSum UNREPRESENTABLE = new CoinSum(0, false);

    CoinSum plus(long coin) {
      if (!representable || coin < 0 || total > Long.MAX_VALUE - coin) {
        return UNREPRESENTABLE;
      }
      return new CoinSum(total + coin, true);
    }
  }

  private final Map<OutRef, OutRef> utxo = new HashMap<>();
  private long txCount;
  private CoinSum fees = CoinSum.ZERO;
  private long conservationChecked;
  private long conservationViolations;

  /** Seed the genesis UTxO with the AVVM (and any non-AVVM) balances. */
  public void seed(List<ByronGenesisUtxo.GenesisEntry> genesis) {
    for (ByronGenesisUtxo.GenesisEntry e : genesis) {
      OutRef entry = ref(e.input(), e.output().coin());
      utxo.put(entry, entry);
    }
  }

  /**
   * Seed a single genesis output by its derived {@code (txId, index)} and lovelace — the generic
   * entry point for any genesis source (e.g. {@code GenesisUtxo.fromByronGenesis}, which derives
   * both AVVM and non-AVVM tx ids).
   */
  public void seedOutput(byte[] txId, long index, long coin) {
    byte[] copy = txId.clone();
    OutRef entry = new OutRef(copy, java.util.Arrays.hashCode(copy), index, coin);
    utxo.put(entry, entry);
  }

  /** Seed a single genesis balance (AVVM redeem key → lovelace). */
  public void seedAvvm(byte[] redeemPubKey, long coin) {
    ByronGenesisUtxo.GenesisEntry e = ByronGenesisUtxo.avvmEntry(redeemPubKey, coin);
    OutRef entry = ref(e.input(), e.output().coin());
    utxo.put(entry, entry);
  }

  /** CN130: as {@link #seedAvvm(byte[], long)} for a genesis that requires network magic. */
  public void seedAvvm(byte[] redeemPubKey, long coin, java.util.OptionalLong testnetMagic) {
    ByronGenesisUtxo.GenesisEntry e = ByronGenesisUtxo.avvmEntry(redeemPubKey, coin, testnetMagic);
    OutRef entry = ref(e.input(), e.output().coin());
    utxo.put(entry, entry);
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

  /**
   * Apply one transaction; returns the count of its dangling (unresolved) inputs. A value-creating
   * transaction is still applied (the fold keeps going, as it does for a dangling input) but is
   * counted by {@link #conservationViolations()} and contributes no fee.
   */
  public long apply(ByronTx tx) {
    txCount++;
    long dangling = 0;
    // Primitive coin sums that never wrap: addCoin sticks at -1 once an added coin is outside
    // 0..2^63-1 or the addition would overflow — the same fail-closed rule CoinSum.plus enforces.
    long inputs = 0L;
    // Byron treats a tx's inputs as a set (Validation.hs: S.fromList (txInputs tx)): a repeated
    // input is one spend and counts once in the fee and in the dangling tally.
    List<ByronTx.Input> ins = tx.inputs();
    if (ins.size() == 1) {
      OutRef removed = utxo.remove(ref(ins.get(0)));
      if (removed == null) {
        dangling++;
      } else {
        inputs = addCoin(inputs, removed.coin);
      }
    } else {
      java.util.Set<OutRef> distinct = java.util.HashSet.newHashSet(ins.size());
      for (ByronTx.Input in : ins) {
        distinct.add(ref(in));
      }
      for (OutRef r : distinct) {
        OutRef spent = utxo.remove(r);
        if (spent == null) {
          dangling++;
        } else {
          inputs = addCoin(inputs, spent.coin);
        }
      }
    }
    List<ByronTx.Output> outs = tx.outputs();
    long outputs = 0L;
    // One tx id (and its hash) shared by every output of this transaction.
    byte[] txId = tx.txId();
    int txIdHash = java.util.Arrays.hashCode(txId);
    for (int i = 0; i < outs.size(); i++) {
      ByronTx.Output out = outs.get(i);
      outputs = addCoin(outputs, out.coin());
      OutRef entry = new OutRef(txId, txIdHash, i, out.coin());
      utxo.put(entry, entry);
    }
    // Conservation is only decidable when every input resolved: otherwise the input sum understates
    // the true consumed value and any tx would read as value creation.
    if (dangling == 0) {
      conservationChecked++;
      CoinSum surplus =
          inputs >= 0 && outputs >= 0 && inputs >= outputs
              ? fees.plus(inputs - outputs)
              : CoinSum.UNREPRESENTABLE;
      if (surplus.representable()) {
        fees = surplus;
      } else {
        // Byron has no minting: outputs above inputs create value, which upstream rejects outright.
        // An unrepresentable sum lands here too — it can only come from a coin no valid chain
        // carries, and a wrapped comparison would be worse than a reported violation.
        conservationViolations++;
      }
    }
    return dangling;
  }

  /**
   * Add one coin to a running total without wrapping: {@code -1} once the total is already
   * unrepresentable, the coin is negative, or the addition would overflow {@code long} — sticky,
   * exactly like {@link CoinSum#plus}.
   */
  private static long addCoin(long total, long coin) {
    if (total < 0 || coin < 0 || total > Long.MAX_VALUE - coin) {
      return -1L;
    }
    return total + coin;
  }

  /** The number of live unspent outputs currently tracked. */
  public int utxoSize() {
    return utxo.size();
  }

  /** The number of transactions applied so far. */
  public long txCount() {
    return txCount;
  }

  /**
   * The accumulated transaction fees (input − output surplus) over every fully-resolved,
   * value-conserving tx. Never negative: a value-creating tx is counted by {@link
   * #conservationViolations()} rather than folded in as a negative "fee".
   */
  public long totalFees() {
    return fees.total();
  }

  /**
   * How many transactions the value-conservation rule could be decided on — i.e. those whose every
   * input resolved. The companion denominator for {@link #conservationViolations()}.
   */
  public long conservationChecked() {
    return conservationChecked;
  }

  /**
   * How many of the {@link #conservationChecked()} transactions violated value conservation:
   * outputs exceeding inputs (Byron cannot mint), or a coin sum outside the representable {@code
   * u64} range. A well-formed chain replayed from genesis yields {@code 0}.
   */
  public long conservationViolations() {
    return conservationViolations;
  }

  private static OutRef ref(ByronTx.Input in) {
    byte[] txId = in.txId();
    return new OutRef(txId, java.util.Arrays.hashCode(txId), in.index());
  }

  private static OutRef ref(ByronTx.Input in, long coin) {
    byte[] txId = in.txId();
    return new OutRef(txId, java.util.Arrays.hashCode(txId), in.index(), coin);
  }
}
