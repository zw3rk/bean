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
package com.zw3rk.bean.ledger.dijkstra.plutus;

import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.b;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.credential;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.RequiredTopLevelGuards;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Account;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.ContextError;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Level;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Pointer;
import com.zw3rk.bean.ledger.dijkstra.plutus.V4TxInfoBuilder.Redeemer;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The {@code TopTxInfo} a top-level guarding Plutus V4 script receives in its {@code GuardingScript
 * [ix, Just topTxInfo]}: Plutus V4 step L4 of the w41 work (J4).
 *
 * <p>The rule is cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} (rc-2026w41),
 * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs} (below {@code TxInfo.hs}):
 * {@code transGuardingTopTxInfo} ({@code :819-925}), which {@code scriptPurposeToScriptInfo} calls
 * for a guarding purpose of the top-level transaction only ({@code :798-807}; inside a
 * sub-transaction the info is {@code Nothing}). It fills the four fields of plutus 1.71's {@code
 * PV4.TopTxInfo}, whose bytes {@link PlutusV4Data#topTxInfo} and {@link
 * PlutusV4Data.TopTxInfoSimplified} write:
 *
 * <ol start="0">
 *   <li>{@code topTxInfoSubTransactions}: each sub-transaction's V4 {@code TxInfo}, {@code
 *       txInfoSubTxIx = Just i}, in {@code sub_transactions} order; each is built from that
 *       sub-transaction's own level as {@code mkDijkstraStAnnSubTx} builds it, the inputs resolved
 *       in the transaction's original UTxO ({@code
 *       eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:134-153, 185-202}). The first that does
 *       not translate fails the whole translation with {@code SubTxContextError txId err} ({@code
 *       :844-856}, Dijkstra context error 17).
 *   <li>{@code topTxInfoDatums}: {@code Map TxId Datum}, for each level (the sub-transactions and
 *       the top) whose {@code required_top_level_guards} names the running script's hash ({@code
 *       ScriptHashObj}) with a datum, its id and that datum ({@code :836-843, 861-863, 922}).
 *   <li>{@code topTxInfoStartingAccountBalanceIntervals}: the top body's {@code
 *       starting_account_balance_intervals} (key 27), translated as {@code
 *       txInfoAccountBalanceIntervals} is ({@code :865-866}).
 *   <li>{@code topTxInfoSimplified}: the batch, the sub-transactions in order and then the top
 *       ({@code foldMapBatch f = foldMap f subTxs <> f ltiTx}, {@code :868-869}; an {@code OMap}
 *       folds in insertion order, {@code libs/cardano-data/src/Data/OMap/Strict.hs:407-410}),
 *       aggregated field by field ({@code :890-918}):
 *       <ul>
 *         <li>ids, top last; inputs, reference inputs, outputs, certificates, guards and proposals:
 *             the concatenation of the batch's {@code TxInfo} fields (a repeat stays);
 *         <li>mints and burns: per level the positive, respectively negative, quantities ({@code
 *             filterMultiAsset}, {@code eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:901-912}),
 *             summed over the batch ({@code Semigroup MultiAsset}, {@code :174-176}), so a mint and
 *             a burn of one asset are not netted;
 *         <li>withdrawals and direct deposits: one entry per account, the amounts summed ({@code
 *             Map.unionWith (<>)}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/
 *             Address.hs:984-985, 1001-1002}), keyed by credential in {@code AccountAddress} order;
 *         <li>the validity interval: the latest lower and the earliest upper bound ({@code
 *             Semigroup ValidityInterval}, {@code
 *             eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:138-145}), then translated;
 *         <li>required top-level guards: the set of every level's keys, in {@code Credential}
 *             order, the datums dropped;
 *         <li>redeemer hashes: the set of the script hashes of every level's redeemer purposes,
 *             ascending;
 *         <li>data: the union of the witness datums, one per hash, ascending;
 *         <li>votes: the union, a later level's vote on the same action replacing an earlier one
 *             ({@code Map.unionWith (flip Map.union)}, {@code
 *             eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:438-440});
 *         <li>the current treasury amount: the first given ({@code F.asum}); donations: the sum.
 *       </ul>
 * </ol>
 *
 * <p><b>Generation.</b> A rule of {@link LeiosPrototype#W42} (plutus 1.71) only: the pin {@code
 * a8202cd7f3} and the live testnet's {@code d93c6546} never build a {@code TopTxInfo} ({@code
 * GuardingScript ix Nothing}, "TODO TopTxInfo should be set"), and the latter runs no V4 script. A
 * top level decoded under an earlier generation is refused.
 *
 * <p>Dijkstra phase 2 (L5) builds a top-level guard's {@code ScriptContext} with it.
 */
public final class V4TopTxInfoBuilder {

  private V4TopTxInfoBuilder() {}

  /**
   * One level as its {@code LedgerTxInfo} holds it: the level ({@link Level}) and {@code
   * ltiScriptHashesUsed}, the script hash of each of its purposes whose needed script is a provided
   * Plutus script ({@code toScriptHashByPurpose}, {@code Dijkstra.hs:147, 199}).
   */
  public record LevelInfo(Level level, Map<Pointer, byte[]> scriptHashesUsed) {

    public LevelInfo {
      Objects.requireNonNull(level, "level");
      scriptHashesUsed = Map.copyOf(scriptHashesUsed);
    }
  }

  /**
   * A {@code TopTxInfo}: its four fields, each as {@link PlutusV4Data#topTxInfo} takes it.
   *
   * @param subTransactions {@code [TxInfo]}, the sub-transactions' (the top's is not listed)
   * @param datums {@code Map TxId Datum}, in {@code TxId} order
   * @param startingAccountBalanceIntervals {@code AccountBalanceIntervals}
   * @param simplified the {@code TopTxInfoSimplified}
   */
  public record TopTxInfo(
      List<PlutusV4Data.TxInfo> subTransactions,
      List<byte[][]> datums,
      List<byte[][]> startingAccountBalanceIntervals,
      PlutusV4Data.TopTxInfoSimplified simplified) {

    public TopTxInfo {
      subTransactions = List.copyOf(subTransactions);
      datums = List.copyOf(datums);
      startingAccountBalanceIntervals = List.copyOf(startingAccountBalanceIntervals);
      Objects.requireNonNull(simplified, "simplified");
    }

    /** The {@code TopTxInfo} {@code Data}. */
    public byte[] toData() {
      List<byte[]> subs = new ArrayList<>(subTransactions.size());
      for (PlutusV4Data.TxInfo info : subTransactions) {
        subs.add(info.toData());
      }
      return PlutusV4Data.topTxInfo(
          subs, datums, startingAccountBalanceIntervals, simplified.toData());
    }
  }

  /**
   * The {@code TopTxInfo} of a top-level guarding script ({@code transGuardingTopTxInfo}).
   *
   * @param top the top level (its body of {@link LeiosPrototype#W42} or later)
   * @param topTxInfo the top level's V4 {@code TxInfo}, {@link V4TxInfoBuilder#txInfo} of {@code
   *     top} (upstream passes it in, built once for every script of the transaction)
   * @param subTransactions the sub-transaction levels in {@code sub_transactions} order, the one at
   *     position {@code i} with {@code subTxIx = i} ({@code DijkstraTxLevels.indexedLevels})
   * @param utxo the transaction's original UTxO, in which every level's inputs are resolved
   * @param slotTime the slot schedule of the validity intervals
   * @param guardingScriptHash the running guard's script hash
   * @throws ContextError {@code SubTxContextError} when a sub-transaction does not translate
   * @throws IllegalStateException for a top level of an earlier generation
   * @throws IllegalArgumentException when the levels are not the transaction's, in order
   */
  public static TopTxInfo topTxInfo(
      LevelInfo top,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      ForecastHorizon horizon,
      byte[] guardingScriptHash) {
    Objects.requireNonNull(slotTime, "slotTime");
    return topTxInfo(
        top,
        topTxInfo,
        subTransactions,
        utxo,
        horizon != null ? slotTime.withHorizon(horizon) : slotTime,
        guardingScriptHash);
  }

  public static TopTxInfo topTxInfo(
      LevelInfo top,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime,
      byte[] guardingScriptHash) {
    Objects.requireNonNull(slotTime, "slotTime");
    DijkstraTransaction topBody = top.level().body();
    if (!topBody.prototype().atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "the Plutus V4 TopTxInfo is a prototype-2026w41 rule (plutus 1.71); this level was"
              + " decoded under "
              + topBody.prototype());
    }
    Objects.requireNonNull(guardingScriptHash, "guardingScriptHash");
    if (top.level().subTxIx().isPresent()
        || topTxInfo.subTxIx().isPresent()
        || !Arrays.equals(topTxInfo.id(), topBody.txId())) {
      throw new IllegalArgumentException("the top level and its TxInfo must be the top's");
    }
    for (int i = 0; i < subTransactions.size(); i++) {
      if (!subTransactions.get(i).level().subTxIx().equals(OptionalLong.of(i))) {
        throw new IllegalArgumentException(
            "sub-transaction " + i + " must be the level with subTxIx " + i);
      }
    }
    return buildBatch(top, topTxInfo, subTransactions, utxo, slotTime).assemble(guardingScriptHash);
  }

  /**
   * The guard-hash-independent parts of a {@link #topTxInfo}: the sub-transactions' {@code TxInfo}s
   * (built at most once per transaction), the batch and its {@code TxInfo}s, and the simplified and
   * starting-interval fields. Built once per transaction and shared by every top-level guarding
   * script; {@link CachedBatch#assemble} adds only the guard's datums.
   */
  public static CachedBatch cachedBatch(
      LevelInfo top,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    Objects.requireNonNull(slotTime, "slotTime");
    DijkstraTransaction topBody = top.level().body();
    if (!topBody.prototype().atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "the Plutus V4 TopTxInfo is a prototype-2026w41 rule (plutus 1.71); this level was"
              + " decoded under "
              + topBody.prototype());
    }
    if (top.level().subTxIx().isPresent()
        || topTxInfo.subTxIx().isPresent()
        || !Arrays.equals(topTxInfo.id(), topBody.txId())) {
      throw new IllegalArgumentException("the top level and its TxInfo must be the top's");
    }
    for (int i = 0; i < subTransactions.size(); i++) {
      if (!subTransactions.get(i).level().subTxIx().equals(OptionalLong.of(i))) {
        throw new IllegalArgumentException(
            "sub-transaction " + i + " must be the level with subTxIx " + i);
      }
    }
    return buildBatch(top, topTxInfo, subTransactions, utxo, slotTime);
  }

  /**
   * As {@link #cachedBatch(LevelInfo, PlutusV4Data.TxInfo, List, Map, SlotTime)}, but reusing the
   * sub-transactions' already-translated {@code TxInfo}s (from {@link #subTxInfos}) instead of
   * translating them again — for a caller that had to judge the sub-transactions before the top
   * level's own {@code TxInfo}.
   */
  public static CachedBatch cachedBatch(
      LevelInfo top,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      List<PlutusV4Data.TxInfo> subInfos,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    Objects.requireNonNull(slotTime, "slotTime");
    DijkstraTransaction topBody = top.level().body();
    if (!topBody.prototype().atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "the Plutus V4 TopTxInfo is a prototype-2026w41 rule (plutus 1.71); this level was"
              + " decoded under "
              + topBody.prototype());
    }
    if (top.level().subTxIx().isPresent()
        || topTxInfo.subTxIx().isPresent()
        || !Arrays.equals(topTxInfo.id(), topBody.txId())) {
      throw new IllegalArgumentException("the top level and its TxInfo must be the top's");
    }
    for (int i = 0; i < subTransactions.size(); i++) {
      if (!subTransactions.get(i).level().subTxIx().equals(OptionalLong.of(i))) {
        throw new IllegalArgumentException(
            "sub-transaction " + i + " must be the level with subTxIx " + i);
      }
    }
    if (subInfos.size() != subTransactions.size()) {
      throw new IllegalArgumentException(
          "the pre-translated sub-transaction TxInfos must match the sub-transactions in order");
    }
    return buildBatch(top, topTxInfo, subTransactions, subInfos, utxo, slotTime);
  }

  /**
   * Each sub-transaction's V4 {@code TxInfo} in {@code sub_transactions} order, translated against
   * the transaction's original UTxO. The first sub-transaction that does not translate fails the
   * whole translation with {@code SubTxContextError txId err} ({@code TxInfo.hs:844-856}).
   *
   * <p>Public so a top-level guard's {@code toPlutusV4Args} can translate the sub-transactions
   * <em>before</em> the top level's own {@code TxInfo}: {@code transGuardingTopTxInfo} judges the
   * sub-transactions first, so a {@code SubTxContextError} takes precedence over a top-level {@code
   * TxInfo} error.
   */
  public static List<PlutusV4Data.TxInfo> subTxInfos(
      List<LevelInfo> subTransactions, Map<Transaction.Input, UtxoEntry> utxo, SlotTime slotTime) {
    // Fresh caches, as before: each sub level sorts and decodes its views once for this call.
    List<V4TxInfoBuilder.LevelCache> caches = new ArrayList<>(subTransactions.size());
    for (LevelInfo sub : subTransactions) {
      caches.add(V4TxInfoBuilder.LevelCache.of(sub.level().body()));
    }
    return subTxInfos(subTransactions, caches, utxo, slotTime);
  }

  /**
   * As {@link #subTxInfos(List, Map, SlotTime)}, over caller-built {@link
   * V4TxInfoBuilder.LevelCache}s — one per sub-transaction, in order — so a level translated here
   * and again for its own scripts (see {@code DijkstraPhase2.SubContext}) sorts and decodes its
   * views once.
   */
  public static List<PlutusV4Data.TxInfo> subTxInfos(
      List<LevelInfo> subTransactions,
      List<V4TxInfoBuilder.LevelCache> caches,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    // topTxInfoSubTransactions (TxInfo.hs:844-856): in order, the first failure is the result.
    List<PlutusV4Data.TxInfo> subInfos = new ArrayList<>(subTransactions.size());
    for (int i = 0; i < subTransactions.size(); i++) {
      LevelInfo sub = subTransactions.get(i);
      try {
        subInfos.add(
            V4TxInfoBuilder.txInfo(
                sub.level(), caches.get(i), utxo, slotTime, sub.scriptHashesUsed()));
      } catch (ContextError err) {
        throw new ContextError(sub.level().body().txId(), err);
      }
    }
    return subInfos;
  }

  private static CachedBatch buildBatch(
      LevelInfo top,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    // One cache per level, shared by the sub-TxInfo translation and the simplified fold below,
    // so neither sorts nor decodes its views twice.
    V4TxInfoBuilder.LevelCache topCache = V4TxInfoBuilder.LevelCache.of(top.level().body());
    List<V4TxInfoBuilder.LevelCache> subCaches = cachesFor(subTransactions);
    return buildBatch(
        top,
        topCache,
        topTxInfo,
        subTransactions,
        subCaches,
        subTxInfos(subTransactions, subCaches, utxo, slotTime),
        utxo,
        slotTime);
  }

  private static CachedBatch buildBatch(
      LevelInfo top,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      List<PlutusV4Data.TxInfo> subInfos,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    return buildBatch(
        top,
        V4TxInfoBuilder.LevelCache.of(top.level().body()),
        topTxInfo,
        subTransactions,
        cachesFor(subTransactions),
        subInfos,
        utxo,
        slotTime);
  }

  /**
   * As {@link #cachedBatch(LevelInfo, PlutusV4Data.TxInfo, List, List, Map, SlotTime)}, over
   * caller-built {@link V4TxInfoBuilder.LevelCache}s — the top level's, then one per
   * sub-transaction in order — so the simplified fold reuses the cached withdrawals and direct
   * deposits instead of re-decoding body key 25 per level. A caller that already holds the caches
   * it translated with (see {@code DijkstraPhase2.TopContext}) passes them here.
   */
  public static CachedBatch cachedBatch(
      LevelInfo top,
      V4TxInfoBuilder.LevelCache topCache,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      List<V4TxInfoBuilder.LevelCache> subCaches,
      List<PlutusV4Data.TxInfo> subInfos,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    Objects.requireNonNull(slotTime, "slotTime");
    Objects.requireNonNull(topCache, "topCache");
    Objects.requireNonNull(subCaches, "subCaches");
    DijkstraTransaction topBody = top.level().body();
    if (!topBody.prototype().atLeast(LeiosPrototype.W42)) {
      throw new IllegalStateException(
          "the Plutus V4 TopTxInfo is a prototype-2026w41 rule (plutus 1.71); this level was"
              + " decoded under "
              + topBody.prototype());
    }
    if (top.level().subTxIx().isPresent()
        || topTxInfo.subTxIx().isPresent()
        || !Arrays.equals(topTxInfo.id(), topBody.txId())) {
      throw new IllegalArgumentException("the top level and its TxInfo must be the top's");
    }
    for (int i = 0; i < subTransactions.size(); i++) {
      if (!subTransactions.get(i).level().subTxIx().equals(OptionalLong.of(i))) {
        throw new IllegalArgumentException(
            "sub-transaction " + i + " must be the level with subTxIx " + i);
      }
    }
    if (subInfos.size() != subTransactions.size() || subCaches.size() != subTransactions.size()) {
      throw new IllegalArgumentException(
          "the pre-translated sub-transaction TxInfos and caches must match the sub-transactions"
              + " in order");
    }
    return buildBatch(
        top, topCache, topTxInfo, subTransactions, subCaches, subInfos, utxo, slotTime);
  }

  /** One pre-sorted view per sub-transaction, in order. */
  private static List<V4TxInfoBuilder.LevelCache> cachesFor(List<LevelInfo> subTransactions) {
    List<V4TxInfoBuilder.LevelCache> caches = new ArrayList<>(subTransactions.size());
    for (LevelInfo sub : subTransactions) {
      caches.add(V4TxInfoBuilder.LevelCache.of(sub.level().body()));
    }
    return caches;
  }

  private static CachedBatch buildBatch(
      LevelInfo top,
      V4TxInfoBuilder.LevelCache topCache,
      PlutusV4Data.TxInfo topTxInfo,
      List<LevelInfo> subTransactions,
      List<V4TxInfoBuilder.LevelCache> subCaches,
      List<PlutusV4Data.TxInfo> subInfos,
      Map<Transaction.Input, UtxoEntry> utxo,
      SlotTime slotTime) {
    DijkstraTransaction topBody = top.level().body();

    // The batch: the sub-transactions in order, then the top (foldMapBatch, :868-873).
    List<LevelInfo> batch = new ArrayList<>(subTransactions);
    batch.add(top);
    List<V4TxInfoBuilder.LevelCache> batchCaches = new ArrayList<>(subCaches);
    batchCaches.add(topCache);
    List<PlutusV4Data.TxInfo> batchInfos = new ArrayList<>(subInfos);
    batchInfos.add(topTxInfo);

    // R5-S1-017: decode every level's required top-level guards once and share the result
    // between the simplified fold and the guard-datum index below, instead of decoding twice.
    // Every level's TxInfo already translated (the batchInfos above), so this decode cannot fail
    // here — it decoded the same bytes already.
    List<Optional<RequiredTopLevelGuards>> batchTopGuards = new ArrayList<>(batch.size());
    for (LevelInfo l : batch) {
      batchTopGuards.add(l.level().body().requiredTopLevelGuardsDecoded());
    }

    return new CachedBatch(
        batch,
        subInfos,
        simplified(batch, batchCaches, batchInfos, slotTime, batchTopGuards),
        V4TxInfoBuilder.accountBalanceIntervals(topBody.startingAccountBalanceIntervalsDecoded()),
        batchTopGuards);
  }

  /**
   * A transaction's {@code TopTxInfo} inputs that do not depend on the guarding script's hash: the
   * sub-transactions' {@code TxInfo}s with the batch's simplified and starting-interval fields.
   * {@link #assemble} adds the guard's datums for one guarding script hash.
   */
  public static final class CachedBatch {
    private final List<LevelInfo> batch;
    private final List<PlutusV4Data.TxInfo> subInfos;
    private final PlutusV4Data.TopTxInfoSimplified simplified;
    private final List<byte[][]> startingAccountBalanceIntervals;
    private final Map<Credential, List<byte[][]>> guardDatumsByCred;
    private List<byte[]> subInfosData;
    private byte[] simplifiedData;

    private CachedBatch(
        List<LevelInfo> batch,
        List<PlutusV4Data.TxInfo> subInfos,
        PlutusV4Data.TopTxInfoSimplified simplified,
        List<byte[][]> startingAccountBalanceIntervals,
        List<Optional<RequiredTopLevelGuards>> batchTopGuards) {
      this.batch = batch;
      this.subInfos = subInfos;
      this.simplified = simplified;
      this.startingAccountBalanceIntervals = startingAccountBalanceIntervals;
      this.guardDatumsByCred = indexGuardDatums(batch, batchTopGuards);
    }

    /** The {@code TopTxInfo} for the guard {@code guardingScriptHash}. */
    public TopTxInfo assemble(byte[] guardingScriptHash) {
      Objects.requireNonNull(guardingScriptHash, "guardingScriptHash");
      return new TopTxInfo(
          subInfos, guardDatums(guardingScriptHash), startingAccountBalanceIntervals, simplified);
    }

    /**
     * The {@code TopTxInfo} {@code Data} for the guard {@code guardingScriptHash}, byte-identical
     * to {@link #assemble(byte[])} followed by {@link TopTxInfo#toData()}, without building the
     * intermediate {@code TopTxInfo} or re-encoding the guard-independent parts.
     */
    public byte[] assembleData(byte[] guardingScriptHash) {
      Objects.requireNonNull(guardingScriptHash, "guardingScriptHash");
      if (subInfosData == null) {
        List<byte[]> data = new ArrayList<>(subInfos.size());
        for (PlutusV4Data.TxInfo info : subInfos) {
          data.add(info.toData());
        }
        subInfosData = data;
      }
      if (simplifiedData == null) {
        simplifiedData = simplified.toData();
      }
      return PlutusV4Data.topTxInfo(
          subInfosData,
          guardDatums(guardingScriptHash),
          startingAccountBalanceIntervals,
          simplifiedData);
    }

    /**
     * {@code batchGuardDatums} ({@code :836-843, 861-863}) for one guard: each level whose required
     * top-level guards name {@code ScriptHashObj guardingScriptHash} with a datum gives {@code txId
     * ↦ datum}; {@code transMap Conway.transTxId transDatum} lists them in {@code TxId} order
     * ({@code :922}). Read from the batch's pre-indexed per-credential entries.
     */
    private List<byte[][]> guardDatums(byte[] guardingScriptHash) {
      List<byte[][]> entries =
          guardDatumsByCred.getOrDefault(Credential.scriptHash(guardingScriptHash), List.of());
      List<byte[][]> data = new ArrayList<>(entries.size());
      for (byte[][] entry : entries) {
        data.add(new byte[][] {b(entry[0]), entry[1]});
      }
      return data;
    }
  }

  // ---- topTxInfoDatums ----------------------------------------------------------------------

  /**
   * The datum-bearing required-top-level-guard entries of the batch, per guard credential, each
   * list in {@code TxId} order. Indexing once per batch replaces the per-guard scan of every
   * level's guards.
   */
  private static Map<Credential, List<byte[][]>> indexGuardDatums(
      List<LevelInfo> batch, List<Optional<RequiredTopLevelGuards>> batchTopGuards) {
    Map<Credential, List<byte[][]>> byCred = new HashMap<>();
    for (int i = 0; i < batch.size(); i++) {
      LevelInfo l = batch.get(i);
      DijkstraTransaction body = l.level().body();
      for (RequiredTopLevelGuards.Entry e :
          batchTopGuards.get(i).map(RequiredTopLevelGuards::entries).orElse(List.of())) {
        if (e.datum().isPresent()) {
          byCred
              .computeIfAbsent(e.credential(), k -> new ArrayList<>())
              .add(new byte[][] {body.txId(), e.datum().get()});
        }
      }
    }
    for (List<byte[][]> entries : byCred.values()) {
      entries.sort((x, y) -> Arrays.compareUnsigned(x[0], y[0]));
    }
    return byCred;
  }

  // ---- topTxInfoSimplified ------------------------------------------------------------------

  private static PlutusV4Data.TopTxInfoSimplified simplified(
      List<LevelInfo> batch,
      List<V4TxInfoBuilder.LevelCache> batchCaches,
      List<PlutusV4Data.TxInfo> batchInfos,
      SlotTime slotTime,
      List<Optional<RequiredTopLevelGuards>> batchTopGuards) {
    List<byte[]> ids = new ArrayList<>();
    List<byte[]> inputs = new ArrayList<>();
    List<byte[]> referenceInputs = new ArrayList<>();
    List<byte[]> outputs = new ArrayList<>();
    List<byte[]> txCerts = new ArrayList<>();
    List<byte[]> guards = new ArrayList<>();
    List<byte[]> proposals = new ArrayList<>();
    Optional<BigInteger> currentTreasuryAmount = Optional.empty();
    BigInteger donations = BigInteger.ZERO;
    for (PlutusV4Data.TxInfo info : batchInfos) {
      ids.add(info.id());
      inputs.addAll(info.inputs());
      referenceInputs.addAll(info.referenceInputs());
      outputs.addAll(info.outputs());
      txCerts.addAll(info.txCerts());
      guards.addAll(info.guards());
      proposals.addAll(info.proposalProcedures());
      if (currentTreasuryAmount.isEmpty()) {
        currentTreasuryAmount = info.currentTreasuryAmount();
      }
      donations = donations.add(info.treasuryDonation());
    }

    Map<AssetId, BigInteger> mints = new HashMap<>();
    Map<AssetId, BigInteger> burns = new HashMap<>();
    List<List<Account>> withdrawals = new ArrayList<>();
    List<List<Account>> directDeposits = new ArrayList<>();
    OptionalLong lower = OptionalLong.empty();
    OptionalLong upper = OptionalLong.empty();
    TreeSet<Credential> requiredGuards = new TreeSet<>(Credential.LEDGER_ORDER);
    TreeSet<byte[]> redeemerHashes = new TreeSet<>(Arrays::compareUnsigned);
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes = new HashMap<>();
    for (int i = 0; i < batch.size(); i++) {
      LevelInfo l = batch.get(i);
      DijkstraTransaction body = l.level().body();
      Transaction tx = body.conway();
      // filterBatchMintsWith (> 0) and (< 0), then the MultiAsset sum (:880-882)
      tx.mint()
          .quantities()
          .forEach(
              (asset, quantity) -> {
                if (quantity.signum() > 0) {
                  mints.merge(asset, quantity, BigInteger::add);
                } else if (quantity.signum() < 0) {
                  burns.merge(asset, quantity, BigInteger::add);
                }
              });
      // The level's pre-sorted views (see buildBatch): the same lists the TxInfo translation
      // used, not a fresh decode of body key 25 per level.
      V4TxInfoBuilder.LevelCache levelCache = batchCaches.get(i);
      withdrawals.add(levelCache.withdrawals());
      directDeposits.add(levelCache.directDeposits());
      lower = latest(lower, tx.validityInterval().start());
      upper = earliest(upper, tx.validityInterval().end());
      // R5-S1-017: the batch's single decode (see buildBatch), not a fresh one per guard fold.
      Optional<RequiredTopLevelGuards> topGuards = batchTopGuards.get(i);
      if (topGuards.isPresent()) {
        for (RequiredTopLevelGuards.Entry e : topGuards.get().entries()) {
          requiredGuards.add(e.credential());
        }
      }
      for (Redeemer r : l.level().redeemers()) {
        byte[] sh = l.scriptHashesUsed().get(r.pointer());
        if (sh == null) {
          // The level's TxInfo translated, so every purpose has its hash (:972-975).
          throw new IllegalArgumentException(
              "a redeemer without a script hash in a level whose TxInfo translated: "
                  + r.pointer());
        }
        redeemerHashes.add(sh);
      }
      // VotingProcedures: Map.unionWith (flip Map.union), the later level's vote wins
      tx.governance()
          .votes()
          .forEach(
              (voter, cast) -> votes.computeIfAbsent(voter, v -> new HashMap<>()).putAll(cast));
    }
    List<Governance.Voter> voters = new ArrayList<>(votes.keySet());
    voters.sort(ScriptContextBuilder.VOTER_ORDER);
    List<byte[]> requiredGuardData = new ArrayList<>(requiredGuards.size());
    for (Credential c : requiredGuards) {
      requiredGuardData.add(credential(c));
    }

    return new PlutusV4Data.TopTxInfoSimplified(
        ids,
        inputs,
        referenceInputs,
        outputs,
        ScriptDataBuilder.mintValueV3(new MultiAsset(mints)),
        ScriptDataBuilder.mintValueV3(new MultiAsset(burns)),
        txCerts,
        V4TxInfoBuilder.accountAmounts(sumByAccount(withdrawals)),
        V4TxInfoBuilder.accountAmounts(sumByAccount(directDeposits)),
        V4TxInfoBuilder.validRange(new Transaction.ValidityInterval(lower, upper), slotTime),
        guards,
        requiredGuardData,
        new ArrayList<>(redeemerHashes),
        mergeDatumMaps(batchInfos),
        V4TxInfoBuilder.votes(votes, voters),
        proposals,
        currentTreasuryAmount,
        donations);
  }

  /**
   * The {@code data} map over the batch: the union of every level's already-hashed {@code
   * TxInfo.data} entries, one per hash ascending — the same map {@code datumMap} builds by hashing
   * every witness datum, without re-hashing. A hash present on several levels keeps the first
   * level's entry (batch order is sub-transactions then top, the order the datum list had), and
   * equal hashes name equal datums.
   */
  private static List<byte[][]> mergeDatumMaps(List<PlutusV4Data.TxInfo> batchInfos) {
    TreeMap<byte[], byte[][]> byHash = new TreeMap<>(Arrays::compareUnsigned);
    for (PlutusV4Data.TxInfo info : batchInfos) {
      for (byte[][] entry : info.data()) {
        byHash.putIfAbsent(entry[0], entry);
      }
    }
    return new ArrayList<>(byHash.values());
  }

  /**
   * {@code Withdrawals} and {@code DirectDeposits} folded over the batch: {@code Map.unionWith
   * (<>)} over {@code Map AccountAddress Coin}, one entry per account in {@code AccountAddress}
   * order with the amounts summed.
   */
  private static List<Account> sumByAccount(List<List<Account>> perLevel) {
    TreeMap<Account, BigInteger> sums = new TreeMap<>(V4TxInfoBuilder.ACCOUNT_ORDER);
    for (List<Account> level : perLevel) {
      for (Account a : level) {
        sums.merge(a, a.coin(), BigInteger::add);
      }
    }
    List<Account> out = new ArrayList<>(sums.size());
    sums.forEach((a, coin) -> out.add(new Account(a.network(), a.credential(), coin)));
    return out;
  }

  /**
   * The lower bound of {@code ValidityInterval}'s {@code <>}: {@code (max <$> b1 <*> b2) <|> b1 <|>
   * b2}, a missing bound being no bound. A {@code SlotNo} is a {@code Word64}.
   */
  private static OptionalLong latest(OptionalLong a, OptionalLong b) {
    if (a.isEmpty() || b.isEmpty()) {
      return a.isEmpty() ? b : a;
    }
    return Long.compareUnsigned(a.getAsLong(), b.getAsLong()) >= 0 ? a : b;
  }

  /** The upper bound: {@code (min <$> h1 <*> h2) <|> h1 <|> h2}. */
  private static OptionalLong earliest(OptionalLong a, OptionalLong b) {
    if (a.isEmpty() || b.isEmpty()) {
      return a.isEmpty() ? b : a;
    }
    return Long.compareUnsigned(a.getAsLong(), b.getAsLong()) <= 0 ? a : b;
  }
}
