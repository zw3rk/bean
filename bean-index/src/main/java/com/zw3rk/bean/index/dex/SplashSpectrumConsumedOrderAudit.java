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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.dex.pending.Dex;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.kalxas.model.Credential;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** Local audit for finding Splash/Spectrum consumed operation-order candidates. */
public final class SplashSpectrumConsumedOrderAudit {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAX_EXAMPLES = 5;
  static final String SETTINGS_SOURCE = "https://spectrum.fi/settings.json";

  static final String SPOT_ORDER_CRED_HEX =
      "dbe7a3d8a1d82990992a38eea1a2efaa68e931e252fc92ca1383809b";
  static final String SPOT_ORDER_V2_CRED_HEX =
      "2025463437ee5d64e89814a66ce7f98cb184a66ae85a2fbbfd750106";
  static final String SPOT_ORDER_V3_CRED_HEX =
      "464eeee89f05aff787d40045af2a40a83fd96c513197d32fbc54ff02";
  static final String SNEKFUN_ORDER_CRED_HEX =
      "9e94e848482ffb2befe7fe6c2f5171c99086b53b3f73f535ff61ca09";
  static final String SWAP_DEFAULT_CRED_HEX =
      "2618e94cdb06792f05ae9b1ec78b0231f4b7f4215b1b4cf52e6342de";
  static final String DEPOSIT_DEFAULT_CRED_HEX =
      "075e09eb0fa89e1dc34691b3c56a7f437e60ac5ea67b338f2e176e20";
  static final String REDEEM_DEFAULT_CRED_HEX =
      "83da79f531c19f9ce4d85359f56968a742cf05cc25ed3ca48c302dee";
  static final String REDEEM_FEE_SWITCH_CRED_HEX =
      "87f504b07add9e1d74ae102f53ab7f9ff2456dee897a43d8e27b348b";
  static final String DEPOSIT_WEIGHTED_CRED_HEX =
      "99b82cb994dc2af44c12cb5daf5ad274211622800467af5bd8c32352";
  static final String REDEEM_WEIGHTED_V2_CRED_HEX =
      "b8a2bba77a5b50ac297032a7b0261f375a269ee3623d65172b384ba7";

  private static final String CFMM_V2_POOL_CRED_HEX =
      "6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69";
  private static final String CFMM_V4_POOL_CRED_HEX =
      "f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc";
  private static final String STABLE_V1_POOL_CRED_HEX =
      "5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b";
  private static final String WEIGHTED_V1_A_POOL_CRED_HEX =
      "cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f";
  private static final String WEIGHTED_V1_B_POOL_CRED_HEX =
      "f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e";

  private static final List<Operation> OPERATIONS =
      List.of(
          new Operation("spotOrder", SPOT_ORDER_CRED_HEX, OperationKind.ORDER),
          new Operation("spotOrderV2", SPOT_ORDER_V2_CRED_HEX, OperationKind.ORDER),
          new Operation("spotOrderV3", SPOT_ORDER_V3_CRED_HEX, OperationKind.ORDER),
          new Operation("snekfunOrder", SNEKFUN_ORDER_CRED_HEX, OperationKind.ORDER),
          new Operation("swapDefault", SWAP_DEFAULT_CRED_HEX, OperationKind.SWAP),
          new Operation("depositDefault", DEPOSIT_DEFAULT_CRED_HEX, OperationKind.DEPOSIT),
          new Operation("redeemDefault", REDEEM_DEFAULT_CRED_HEX, OperationKind.REDEEM),
          new Operation("redeemFeeSwitch", REDEEM_FEE_SWITCH_CRED_HEX, OperationKind.REDEEM),
          new Operation("depositWeighted", DEPOSIT_WEIGHTED_CRED_HEX, OperationKind.DEPOSIT),
          new Operation("redeemWeightedV2", REDEEM_WEIGHTED_V2_CRED_HEX, OperationKind.REDEEM));

  private static final Map<String, Operation> OPERATIONS_BY_CREDENTIAL = byCredential(OPERATIONS);

  private static final List<PoolCredential> POOL_CONTEXT_CREDENTIALS =
      List.of(
          new PoolCredential(
              "cfmm:v1",
              SpectrumLegacyCfmm.POOL_CRED_HEX,
              Dex.SPECTRUM_LEGACY_CFMM,
              new SpectrumLegacyCfmm()),
          new PoolCredential("cfmm:v2", CFMM_V2_POOL_CRED_HEX, null, null),
          new PoolCredential("cfmm:v4", CFMM_V4_POOL_CRED_HEX, null, null),
          new PoolCredential(
              "cfmm:v5",
              SplashCurrentCfmm.CFMM_V5_POOL_CRED_HEX,
              Dex.SPLASH_CURRENT_CFMM,
              new SplashCurrentCfmm()),
          new PoolCredential(
              "cfmm:v6",
              SplashCurrentCfmm.CFMM_V6_POOL_CRED_HEX,
              Dex.SPLASH_CURRENT_CFMM,
              new SplashCurrentCfmm()),
          new PoolCredential("stable:v1", STABLE_V1_POOL_CRED_HEX, null, null),
          new PoolCredential("weighted:v1", WEIGHTED_V1_A_POOL_CRED_HEX, null, null),
          new PoolCredential("weighted:v1", WEIGHTED_V1_B_POOL_CRED_HEX, null, null),
          new PoolCredential(
              "weighted:v2",
              SplashWeightedV2.WEIGHTED_V2_POOL_CRED_HEX,
              Dex.SPLASH_WEIGHTED_V2,
              new SplashWeightedV2()));

  private static final Map<String, PoolCredential> POOL_CREDENTIALS_BY_CREDENTIAL =
      byPoolCredential(POOL_CONTEXT_CREDENTIALS);

  private SplashSpectrumConsumedOrderAudit() {}

  /** Scan source/settings-pinned Splash/Spectrum operation credentials in the index. */
  public static Summary scan(QueryIndex index) {
    return scan(index, ignored -> {}, 0);
  }

  /** Scan the index and periodically publish partial summaries for durable audit artifacts. */
  public static Summary scan(QueryIndex index, Consumer<Summary> progress, long progressEvery) {
    return scan(index, progress, progressEvery, ScanOptions.unbounded());
  }

  /** Scan the index with explicit bounds for positive-evidence audit runs. */
  public static Summary scan(
      QueryIndex index, Consumer<Summary> progress, long progressEvery, ScanOptions options) {
    ScanOptions scanOptions = options == null ? ScanOptions.unbounded() : options;
    Accumulator acc = new Accumulator(index, scanOptions);
    long[] accepted = new long[] {0};
    java.util.function.BiConsumer<Operation, Match> accept =
        (operation, match) -> {
          acc.accept(operation, match);
          accepted[0]++;
          if (progressEvery > 0 && accepted[0] % progressEvery == 0) {
            progress.accept(acc.summary());
          }
          if (acc.shouldStop()) {
            throw StopScan.INSTANCE;
          }
        };
    try {
      if (index instanceof OffHeapIndex offHeap) {
        for (Operation operation : OPERATIONS) {
          offHeap.forEachMatchByPaymentCredential(
              scriptCredential(operation.credentialHex()),
              match -> accept.accept(operation, match));
        }
      } else {
        for (Operation operation : OPERATIONS) {
          index
              .matchesByPaymentCredential(scriptCredential(operation.credentialHex()))
              .forEach(match -> accept.accept(operation, match));
        }
      }
      acc.markComplete();
    } catch (StopScan ignored) {
      // The summary carries the explicit bounded stop reason.
    }
    Summary summary = acc.summary();
    progress.accept(summary);
    return summary;
  }

  static Summary scan(Iterable<Match> matches) {
    Accumulator acc = new Accumulator(null, ScanOptions.unbounded());
    for (Match match : matches) {
      acc.accept(null, match);
    }
    acc.markComplete();
    return acc.summary();
  }

  private static Credential scriptCredential(String hex) {
    return Credential.scriptHash(HEX.parseHex(hex));
  }

  public record ScanOptions(long maxCredentialMatches, boolean stopAfterRequirements) {
    public ScanOptions {
      if (maxCredentialMatches < 0) {
        throw new IllegalArgumentException("maxCredentialMatches must be non-negative");
      }
    }

    public static ScanOptions unbounded() {
      return new ScanOptions(0, false);
    }
  }

  private static final class StopScan extends RuntimeException {
    private static final StopScan INSTANCE = new StopScan();

    private StopScan() {
      super(null, null, false, false);
    }
  }

  private static final class Accumulator {
    private final QueryIndex contextIndex;
    private final ScanOptions options;
    private final EnumMap<OperationKind, Long> operationKindCounts =
        new EnumMap<>(OperationKind.class);
    private final Map<String, Long> operationCounts = new LinkedHashMap<>();
    private final Map<String, Long> spentOperationCounts = new LinkedHashMap<>();
    private final Map<String, Long> redeemerClassCounts = new LinkedHashMap<>();
    private final Set<String> consumedTxIds = new LinkedHashSet<>();
    private final Set<String> beforePoolContextKeys = new LinkedHashSet<>();
    private final Set<String> afterPoolContextKeys = new LinkedHashSet<>();
    private long credentialMatches;
    private long wrongAddress;
    private long operationCandidates;
    private long orderCandidates;
    private long nonOrderOperationCandidates;
    private long unspentOrderRefs;
    private long spentOrderRefs;
    private long unspentOperationRefs;
    private long spentOperationRefs;
    private long datumNone;
    private long datumHash;
    private long datumInline;
    private long nativeAssetOrderRefs;
    private long spentWithRedeemer;
    private long spentWithoutRedeemer;
    private long consumedTxRecords;
    private long consumedTxRecordsMissing;
    private long beforePoolContexts;
    private long afterPoolContexts;
    private long consumedTxsWithBeforePoolContext;
    private long consumedTxsWithAfterPoolContext;
    private long consumedTxsWithBeforeAndAfterPoolContext;
    private String requirementsSatisfiedTxId;
    private boolean scanComplete;
    private String stopReason = "not_started";
    private final List<CandidateExample> operationExamples = new ArrayList<>();
    private final List<CandidateExample> candidateOrderExamples = new ArrayList<>();
    private final List<CandidateExample> spentOrderExamples = new ArrayList<>();
    private final List<CandidateExample> redeemerExamples = new ArrayList<>();
    private final List<CandidateExample> wrongAddressExamples = new ArrayList<>();
    private final List<ConsumedTxExample> consumedTxExamples = new ArrayList<>();
    private final List<PoolContextExample> beforePoolContextExamples = new ArrayList<>();
    private final List<PoolContextExample> afterPoolContextExamples = new ArrayList<>();

    private Accumulator(QueryIndex contextIndex, ScanOptions options) {
      this.contextIndex = contextIndex;
      this.options = options;
      for (Operation operation : OPERATIONS) {
        operationCounts.put(operation.name(), 0L);
        spentOperationCounts.put(operation.name(), 0L);
      }
    }

    private void accept(Operation queriedOperation, Match match) {
      credentialMatches++;
      Optional<Operation> actual = operationOf(match);
      if (actual.isEmpty()
          || (queriedOperation != null && !queriedOperation.equals(actual.orElseThrow()))) {
        wrongAddress++;
        capture(wrongAddressExamples, CandidateExample.of(match, null));
        return;
      }
      Operation operation = actual.orElseThrow();
      operationCandidates++;
      operationCounts.merge(operation.name(), 1L, Long::sum);
      operationKindCounts.merge(operation.kind(), 1L, Long::sum);
      capture(operationExamples, CandidateExample.of(match, operation));

      boolean order = operation.kind() == OperationKind.ORDER;
      if (order) {
        orderCandidates++;
        capture(candidateOrderExamples, CandidateExample.of(match, operation));
        if (!match.assets().isEmpty()) {
          nativeAssetOrderRefs++;
        }
      } else {
        nonOrderOperationCandidates++;
      }
      switch (match.datum().kind()) {
        case NONE -> datumNone++;
        case HASH -> datumHash++;
        case INLINE -> datumInline++;
      }
      Match.Spend spend = match.spentAt();
      if (spend == null) {
        unspentOperationRefs++;
        if (order) {
          unspentOrderRefs++;
        }
        return;
      }

      spentOperationRefs++;
      spentOperationCounts.merge(operation.name(), 1L, Long::sum);
      if (order) {
        spentOrderRefs++;
        capture(spentOrderExamples, CandidateExample.of(match, operation));
      }
      byte[] redeemer = spend.redeemer();
      if (redeemer == null) {
        spentWithoutRedeemer++;
      } else {
        spentWithRedeemer++;
        String redeemerClass = redeemerClass(redeemer);
        redeemerClassCounts.merge(redeemerClass, 1L, Long::sum);
        capture(redeemerExamples, CandidateExample.of(match, operation));
      }
      collectConsumedTxContext(match, operation, spend);
    }

    private void collectConsumedTxContext(Match match, Operation operation, Match.Spend spend) {
      String consumedTxId = HEX.formatHex(spend.spendingTxId());
      if (!consumedTxIds.add(consumedTxId)) {
        return;
      }
      Optional<TxRecord> txRecord =
          contextIndex == null ? Optional.empty() : contextIndex.tx(spend.spendingTxId());
      if (txRecord.isPresent()) {
        consumedTxRecords++;
      } else {
        consumedTxRecordsMissing++;
      }
      capture(
          consumedTxExamples,
          ConsumedTxExample.of(consumedTxId, operation.name(), operation.kind(), spend, txRecord));
      if (contextIndex == null) {
        return;
      }

      boolean foundBefore = false;
      for (Match pool : contextIndex.spentBy(spend.spendingTxId())) {
        Optional<PoolCredential> poolCredential = poolCredentialOf(pool);
        if (poolCredential.isEmpty()) {
          continue;
        }
        String key = consumedTxId + ":before:" + pool.ref();
        if (beforePoolContextKeys.add(key)) {
          beforePoolContexts++;
          foundBefore = true;
          capture(
              beforePoolContextExamples,
              PoolContextExample.of("before", consumedTxId, pool, poolCredential.orElseThrow()));
        }
      }

      boolean foundAfter = false;
      for (Match pool : contextIndex.createdBy(spend.spendingTxId())) {
        Optional<PoolCredential> poolCredential = poolCredentialOf(pool);
        if (poolCredential.isEmpty()) {
          continue;
        }
        String key = consumedTxId + ":after:" + pool.ref();
        if (afterPoolContextKeys.add(key)) {
          afterPoolContexts++;
          foundAfter = true;
          capture(
              afterPoolContextExamples,
              PoolContextExample.of("after", consumedTxId, pool, poolCredential.orElseThrow()));
        }
      }

      if (foundBefore) {
        consumedTxsWithBeforePoolContext++;
      }
      if (foundAfter) {
        consumedTxsWithAfterPoolContext++;
      }
      if (foundBefore && foundAfter) {
        consumedTxsWithBeforeAndAfterPoolContext++;
        if (requirementsSatisfiedTxId == null) {
          requirementsSatisfiedTxId = consumedTxId;
        }
      }
    }

    private boolean shouldStop() {
      if (options.stopAfterRequirements()
          && spentOrderRefs > 0
          && consumedTxIds.size() > 0
          && consumedTxsWithBeforeAndAfterPoolContext > 0) {
        stopReason = "requirements_satisfied";
        return true;
      }
      if (options.maxCredentialMatches() > 0
          && credentialMatches >= options.maxCredentialMatches()) {
        stopReason = "max_credential_matches";
        return true;
      }
      return false;
    }

    private void markComplete() {
      scanComplete = true;
      stopReason = "complete";
    }

    private Summary summary() {
      return new Summary(
          credentialMatches,
          wrongAddress,
          operationCandidates,
          orderCandidates,
          nonOrderOperationCandidates,
          unspentOrderRefs,
          spentOrderRefs,
          unspentOperationRefs,
          spentOperationRefs,
          datumNone,
          datumHash,
          datumInline,
          nativeAssetOrderRefs,
          spentWithRedeemer,
          spentWithoutRedeemer,
          consumedTxIds.size(),
          consumedTxRecords,
          consumedTxRecordsMissing,
          beforePoolContexts,
          afterPoolContexts,
          consumedTxsWithBeforePoolContext,
          consumedTxsWithAfterPoolContext,
          consumedTxsWithBeforeAndAfterPoolContext,
          requirementsSatisfiedTxId,
          scanComplete,
          stopReason,
          options.maxCredentialMatches(),
          options.stopAfterRequirements(),
          Map.copyOf(operationKindCounts),
          Map.copyOf(operationCounts),
          Map.copyOf(spentOperationCounts),
          Map.copyOf(redeemerClassCounts),
          operationExamples,
          candidateOrderExamples,
          spentOrderExamples,
          consumedTxExamples,
          redeemerExamples,
          beforePoolContextExamples,
          afterPoolContextExamples,
          wrongAddressExamples);
    }
  }

  private enum OperationKind {
    ORDER,
    SWAP,
    DEPOSIT,
    REDEEM
  }

  private record Operation(String name, String credentialHex, OperationKind kind) {}

  private record PoolCredential(String family, String credentialHex, Dex dex, DexDef def) {}

  private static Optional<Operation> operationOf(Match match) {
    return CardanoAddress.paymentCredentialHex(match.address())
        .flatMap(credential -> Optional.ofNullable(OPERATIONS_BY_CREDENTIAL.get(credential)));
  }

  private static Optional<PoolCredential> poolCredentialOf(Match match) {
    return CardanoAddress.paymentCredentialHex(match.address())
        .flatMap(credential -> Optional.ofNullable(POOL_CREDENTIALS_BY_CREDENTIAL.get(credential)));
  }

  private static Map<String, Operation> byCredential(List<Operation> operations) {
    Map<String, Operation> byCredential = new LinkedHashMap<>();
    for (Operation operation : operations) {
      byCredential.put(operation.credentialHex(), operation);
    }
    return Map.copyOf(byCredential);
  }

  private static Map<String, PoolCredential> byPoolCredential(List<PoolCredential> credentials) {
    Map<String, PoolCredential> byCredential = new LinkedHashMap<>();
    for (PoolCredential credential : credentials) {
      byCredential.put(credential.credentialHex(), credential);
    }
    return Map.copyOf(byCredential);
  }

  private static void capture(List<? super CandidateExample> examples, CandidateExample example) {
    if (examples.size() < MAX_EXAMPLES) {
      examples.add(example);
    }
  }

  private static void capture(List<ConsumedTxExample> examples, ConsumedTxExample example) {
    if (examples.size() < MAX_EXAMPLES) {
      examples.add(example);
    }
  }

  private static void capture(List<PoolContextExample> examples, PoolContextExample example) {
    if (examples.size() < MAX_EXAMPLES) {
      examples.add(example);
    }
  }

  private record CandidateExample(
      String ref,
      String txId,
      long outputIndex,
      long createdSlot,
      String operation,
      String operationKind,
      String datum,
      String datumHash,
      boolean spent,
      String spendingTxId,
      Long spendSlot,
      Long spendInputIndex,
      boolean nativeAssets,
      String redeemer,
      String redeemerHash,
      String redeemerClass) {

    private static CandidateExample of(Match match, Operation operation) {
      Match.Spend spend = match.spentAt();
      byte[] redeemer = spend == null ? null : spend.redeemer();
      return new CandidateExample(
          match.ref().toString(),
          match.ref().txIdHex(),
          match.ref().index(),
          match.createdAt().slot(),
          operation == null ? null : operation.name(),
          operation == null ? null : operationKindName(operation.kind()),
          datumKind(match),
          SplashSpectrumConsumedOrderAudit.datumHash(match),
          spend != null,
          spend == null ? null : HEX.formatHex(spend.spendingTxId()),
          spend == null ? null : spend.point().slot(),
          spend == null ? null : spend.inputIndex(),
          !match.assets().isEmpty(),
          redeemer == null ? "none" : "present",
          redeemer == null ? null : HEX.formatHex(Blake2b.hash256(redeemer)),
          SplashSpectrumConsumedOrderAudit.redeemerClass(redeemer));
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("ref", ref)
              .str("tx_id", txId)
              .num("output_index", outputIndex)
              .num("created_slot", createdSlot)
              .str("operation", operation)
              .str("operation_kind", operationKind)
              .str("datum", datum)
              .str("datum_hash", datumHash)
              .bool("spent", spent)
              .bool("native_assets", nativeAssets)
              .str("redeemer", redeemer);
      if (spendingTxId != null) {
        obj.str("spending_tx_id", spendingTxId)
            .num("spend_slot", spendSlot)
            .num("spend_input_index", spendInputIndex);
      }
      if (redeemerHash != null) {
        obj.str("redeemer_hash", redeemerHash).str("redeemer_class", redeemerClass);
      }
      return obj.build();
    }
  }

  private record ConsumedTxExample(
      String txId,
      String operation,
      String operationKind,
      long spendSlot,
      String spendBlockHash,
      Long txSlot,
      Long blockNo,
      Integer blockIndex) {

    private static ConsumedTxExample of(
        String txId,
        String operation,
        OperationKind operationKind,
        Match.Spend spend,
        Optional<TxRecord> record) {
      return new ConsumedTxExample(
          txId,
          operation,
          operationKindName(operationKind),
          spend.point().slot(),
          spend.point().hashHex(),
          record.map(TxRecord::slot).orElse(null),
          record.map(TxRecord::blockNo).orElse(null),
          record.map(TxRecord::blockIndex).orElse(null));
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("tx_id", txId)
              .str("operation", operation)
              .str("operation_kind", operationKind)
              .num("spend_slot", spendSlot)
              .str("spend_block_hash", spendBlockHash);
      if (txSlot != null) {
        obj.num("tx_slot", txSlot).num("block_no", blockNo).num("block_index", blockIndex);
      }
      return obj.build();
    }
  }

  private record PoolContextExample(
      String phase,
      String consumedTxId,
      String ref,
      String txId,
      long outputIndex,
      long createdSlot,
      String family,
      String credential,
      String dex,
      String poolId,
      String datum,
      String datumHash,
      boolean spent,
      String spendingTxId,
      Long spendSlot,
      Long spendInputIndex) {

    private static PoolContextExample of(
        String phase, String consumedTxId, Match match, PoolCredential credential) {
      Match.Spend spend = match.spentAt();
      return new PoolContextExample(
          phase,
          consumedTxId,
          match.ref().toString(),
          match.ref().txIdHex(),
          match.ref().index(),
          match.createdAt().slot(),
          credential.family(),
          credential.credentialHex(),
          credential.dex() == null ? null : credential.dex().name(),
          credential.def() == null ? null : credential.def().poolIdOf(match.assets()).orElse(null),
          datumKind(match),
          SplashSpectrumConsumedOrderAudit.datumHash(match),
          spend != null,
          spend == null ? null : HEX.formatHex(spend.spendingTxId()),
          spend == null ? null : spend.point().slot(),
          spend == null ? null : spend.inputIndex());
    }

    private String toJson() {
      Json.Obj obj =
          Json.obj()
              .str("phase", phase)
              .str("consumed_tx_id", consumedTxId)
              .str("ref", ref)
              .str("tx_id", txId)
              .num("output_index", outputIndex)
              .num("created_slot", createdSlot)
              .str("family", family)
              .str("credential", credential)
              .str("dex", dex)
              .str("pool_id", poolId)
              .str("datum", datum)
              .str("datum_hash", datumHash)
              .bool("spent", spent);
      if (spendingTxId != null) {
        obj.str("spending_tx_id", spendingTxId)
            .num("spend_slot", spendSlot)
            .num("spend_input_index", spendInputIndex);
      }
      return obj.build();
    }
  }

  private static String examplesJson(List<?> examples) {
    Json.Arr arr = Json.arr();
    for (Object example : examples) {
      if (example instanceof CandidateExample c) {
        arr.raw(c.toJson());
      } else if (example instanceof ConsumedTxExample c) {
        arr.raw(c.toJson());
      } else if (example instanceof PoolContextExample p) {
        arr.raw(p.toJson());
      }
    }
    return arr.build();
  }

  private static String manifestJson() {
    Json.Arr arr = Json.arr();
    for (Operation operation : OPERATIONS) {
      arr.raw(
          Json.obj()
              .str("operation", operation.name())
              .str("operation_kind", operationKindName(operation.kind()))
              .str("credential", operation.credentialHex())
              .build());
    }
    return arr.build();
  }

  private static String poolContextCredentialsJson() {
    Json.Arr arr = Json.arr();
    for (PoolCredential credential : POOL_CONTEXT_CREDENTIALS) {
      arr.raw(
          Json.obj()
              .str("family", credential.family())
              .str("credential", credential.credentialHex())
              .str("dex", credential.dex() == null ? null : credential.dex().name())
              .bool("source_artifact_resolved", credential.dex() != null)
              .build());
    }
    return arr.build();
  }

  private static String countsByOperationJson(Map<String, Long> counts) {
    Json.Obj obj = Json.obj();
    for (Operation operation : OPERATIONS) {
      obj.num(operation.name(), counts.getOrDefault(operation.name(), 0L));
    }
    return obj.build();
  }

  private static String countsByKindJson(Map<OperationKind, Long> counts) {
    Json.Obj obj = Json.obj();
    for (OperationKind kind : OperationKind.values()) {
      obj.num(operationKindName(kind), counts.getOrDefault(kind, 0L));
    }
    return obj.build();
  }

  private static String dynamicCountsJson(Map<String, Long> counts) {
    Json.Obj obj = Json.obj();
    for (Map.Entry<String, Long> e : counts.entrySet()) {
      obj.num(e.getKey(), e.getValue());
    }
    return obj.build();
  }

  private static String datumKind(Match match) {
    return switch (match.datum().kind()) {
      case NONE -> "none";
      case HASH -> "hash";
      case INLINE -> "inline";
    };
  }

  private static String datumHash(Match match) {
    byte[] hash = match.datum().hash();
    return hash == null ? null : HEX.formatHex(hash);
  }

  private static String redeemerClass(byte[] raw) {
    if (raw == null) {
      return null;
    }
    try {
      PlutusData data = PlutusData.decode(raw);
      if (data instanceof PlutusData.Constr c) {
        return "constr_" + c.alternative();
      }
      return "non_constr";
    } catch (RuntimeException e) {
      return "malformed";
    }
  }

  private static String operationKindName(OperationKind kind) {
    return switch (kind) {
      case ORDER -> "order";
      case SWAP -> "swap";
      case DEPOSIT -> "deposit";
      case REDEEM -> "redeem";
    };
  }

  public record Summary(
      long credentialMatches,
      long wrongAddress,
      long operationCandidates,
      long orderCandidates,
      long nonOrderOperationCandidates,
      long unspentOrderRefs,
      long spentOrderRefs,
      long unspentOperationRefs,
      long spentOperationRefs,
      long datumNone,
      long datumHash,
      long datumInline,
      long nativeAssetOrderRefs,
      long spentWithRedeemer,
      long spentWithoutRedeemer,
      long consumedTransactions,
      long consumedTxRecords,
      long consumedTxRecordsMissing,
      long beforePoolContexts,
      long afterPoolContexts,
      long consumedTxsWithBeforePoolContext,
      long consumedTxsWithAfterPoolContext,
      long consumedTxsWithBeforeAndAfterPoolContext,
      String requirementsSatisfiedTxId,
      boolean scanComplete,
      String stopReason,
      long maxCredentialMatches,
      boolean stopAfterRequirements,
      Map<OperationKind, Long> operationKindCounts,
      Map<String, Long> operationCounts,
      Map<String, Long> spentOperationCounts,
      Map<String, Long> redeemerClassCounts,
      List<CandidateExample> operationExamples,
      List<CandidateExample> candidateOrderExamples,
      List<CandidateExample> spentOrderExamples,
      List<ConsumedTxExample> consumedTxExamples,
      List<CandidateExample> redeemerExamples,
      List<PoolContextExample> beforePoolContextExamples,
      List<PoolContextExample> afterPoolContextExamples,
      List<CandidateExample> wrongAddressExamples) {

    public Summary {
      operationKindCounts = Map.copyOf(operationKindCounts);
      operationCounts = Map.copyOf(operationCounts);
      spentOperationCounts = Map.copyOf(spentOperationCounts);
      redeemerClassCounts = Map.copyOf(redeemerClassCounts);
      operationExamples = List.copyOf(operationExamples);
      candidateOrderExamples = List.copyOf(candidateOrderExamples);
      spentOrderExamples = List.copyOf(spentOrderExamples);
      consumedTxExamples = List.copyOf(consumedTxExamples);
      redeemerExamples = List.copyOf(redeemerExamples);
      beforePoolContextExamples = List.copyOf(beforePoolContextExamples);
      afterPoolContextExamples = List.copyOf(afterPoolContextExamples);
      wrongAddressExamples = List.copyOf(wrongAddressExamples);
    }

    public String toJson() {
      return toJson("complete");
    }

    String toJson(String status) {
      return Json.obj()
          .str("status", status)
          .str("dex_group", "SPLASH_SPECTRUM")
          .str("settings_source", SETTINGS_SOURCE)
          .bool("public_coverage_claim", false)
          .bool(
              "requirements_satisfied",
              SplashSpectrumConsumedOrderAudit.requirementsSatisfied(this))
          .raw(
              "scan",
              Json.obj()
                  .bool("complete", scanComplete)
                  .str("stop_reason", stopReason)
                  .num("max_credential_matches", maxCredentialMatches)
                  .bool("stop_after_requirements", stopAfterRequirements)
                  .build())
          .raw("operation_manifest", manifestJson())
          .raw("pool_context_credentials", poolContextCredentialsJson())
          .num("credential_matches", credentialMatches)
          .num("wrong_address", wrongAddress)
          .num("operation_candidates", operationCandidates)
          .num("candidate_order_refs", orderCandidates)
          .num("non_order_operation_candidates", nonOrderOperationCandidates)
          .raw(
              "spend_status",
              Json.obj()
                  .num("unspent_order_refs", unspentOrderRefs)
                  .num("spent_order_refs", spentOrderRefs)
                  .num("unspent_operation_refs", unspentOperationRefs)
                  .num("spent_operation_refs", spentOperationRefs)
                  .num("spent_with_redeemer", spentWithRedeemer)
                  .num("spent_without_redeemer", spentWithoutRedeemer)
                  .build())
          .raw(
              "datum",
              Json.obj()
                  .num("none", datumNone)
                  .num("hash", datumHash)
                  .num("inline", datumInline)
                  .build())
          .num("native_asset_order_refs", nativeAssetOrderRefs)
          .raw("operation_kinds", countsByKindJson(operationKindCounts))
          .raw("operations", countsByOperationJson(operationCounts))
          .raw("spent_operations", countsByOperationJson(spentOperationCounts))
          .raw(
              "consumed_transactions",
              Json.obj()
                  .num("count", consumedTransactions)
                  .num("tx_records", consumedTxRecords)
                  .num("missing_tx_records", consumedTxRecordsMissing)
                  .build())
          .raw(
              "redeemer_classes",
              Json.obj()
                  .num("spent_with_redeemer", spentWithRedeemer)
                  .num("spent_without_redeemer", spentWithoutRedeemer)
                  .raw("classes", dynamicCountsJson(redeemerClassCounts))
                  .build())
          .raw(
              "pool_context",
              Json.obj()
                  .num("before", beforePoolContexts)
                  .num("after", afterPoolContexts)
                  .num("consumed_txs_with_before", consumedTxsWithBeforePoolContext)
                  .num("consumed_txs_with_after", consumedTxsWithAfterPoolContext)
                  .num(
                      "consumed_txs_with_before_and_after_pool_context",
                      consumedTxsWithBeforeAndAfterPoolContext)
                  .str("requirements_satisfied_tx_id", requirementsSatisfiedTxId)
                  .build())
          .raw(
              "examples",
              Json.obj()
                  .raw("operation_refs", examplesJson(operationExamples))
                  .raw("candidate_order_refs", examplesJson(candidateOrderExamples))
                  .raw("spent_order_refs", examplesJson(spentOrderExamples))
                  .raw("consumed_transactions", examplesJson(consumedTxExamples))
                  .raw("redeemers", examplesJson(redeemerExamples))
                  .raw("before_pool_contexts", examplesJson(beforePoolContextExamples))
                  .raw("after_pool_contexts", examplesJson(afterPoolContextExamples))
                  .raw("wrong_addresses", examplesJson(wrongAddressExamples))
                  .build())
          .build();
    }
  }

  public static boolean hasSpentOrder(Summary summary) {
    return summary.spentOrderRefs() > 0;
  }

  public static boolean hasConsumedTransaction(Summary summary) {
    return summary.consumedTransactions() > 0;
  }

  public static boolean hasBeforePoolContext(Summary summary) {
    return summary.beforePoolContexts() > 0;
  }

  public static boolean hasAfterPoolContext(Summary summary) {
    return summary.afterPoolContexts() > 0;
  }

  public static boolean hasBeforeAndAfterPoolContext(Summary summary) {
    return summary.consumedTxsWithBeforeAndAfterPoolContext() > 0;
  }

  public static boolean requirementsSatisfied(Summary summary) {
    return hasSpentOrder(summary)
        && hasConsumedTransaction(summary)
        && hasBeforeAndAfterPoolContext(summary);
  }
}
