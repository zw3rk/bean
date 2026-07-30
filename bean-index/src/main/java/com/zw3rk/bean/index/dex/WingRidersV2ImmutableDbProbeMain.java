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
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.kalxas.adapter.LedgerValueAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import com.zw3rk.bean.storage.api.SettledBlockReader.Block;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/** Read-only operator diagnostic for WingRiders V2 settled-chain export RCA. */
public final class WingRidersV2ImmutableDbProbeMain {

  private static final HexFormat HEX = HexFormat.of();
  private static final WingRidersV2 DEF = new WingRidersV2();
  private static final List<Target> TARGETS =
      List.of(
          new Target(
              "add_liquidity_61d6",
              11_399_305L,
              "b0af9113c9294dc0e2ba9ccdd03b810ac8fc6f6dd81159c16cf7c0e0a2f64eda",
              "61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71"),
          new Target(
              "add_liquidity_61d6_hash_lookup_block",
              11_399_480L,
              "b0af9113c9294dc0e2ba9ccdd03b810ac8fc6f6dd81159c16cf7c0e0a2f64eda",
              "61d685eadf7f52db4602b19c52f3c95ce5797593fa7194b340ee4f21a8d2bc71"),
          new Target(
              "withdraw_liquidity_1e39",
              11_404_620L,
              "c2127ce43f9febad0b60a6999a099e2aa75035271a8ceeef08194518ff11dddc",
              "1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d"),
          new Target(
              "withdraw_liquidity_1e39_hash_lookup_block",
              11_404_795L,
              "c2127ce43f9febad0b60a6999a099e2aa75035271a8ceeef08194518ff11dddc",
              "1e3937f0cebcae66fe4599a27cd42a8f36fbb629970e1a6471188f07f27a6d3d"));

  private WingRidersV2ImmutableDbProbeMain() {}

  public static void main(String[] args) throws Exception {
    Map<String, String> opts = parse(args);
    String dbPath =
        firstNonBlank(opts.get("--immutabledb"), System.getenv("WINGRIDERS_PROBE_IMMUTABLEDB"));
    if (dbPath.isEmpty()) {
      throw new IllegalArgumentException("missing --immutabledb=<immutable-db>");
    }
    Path out =
        Path.of(
            firstNonBlank(
                opts.get("--out"),
                System.getenv("WINGRIDERS_PROBE_OUT"),
                "build/reports/wingriders-v2-immutabledb-probe.txt"));
    if (out.getParent() != null) {
      Files.createDirectories(out.getParent());
    }
    String report = probe(Path.of(dbPath));
    Files.writeString(out, report);
    validateDiagnosticReport(report);
    System.out.println("wrote " + out);
  }

  static String probe(Path dbPath) {
    StringBuilder report = new StringBuilder();
    try (SettledBlockReader db = SettledBlockReader.open(dbPath)) {
      Optional<Block> tip = db.tip();
      long firstNo = tip.map(t -> t.blockNumber() - db.size() + 1).orElse(0L);
      report
          .append("probe_mode=diagnostic_single_block\n")
          .append("production_export_evidence=false\n")
          .append("uses_off_heap_index=false\n")
          .append("immutable_db=")
          .append(dbPath)
          .append('\n')
          .append("size=")
          .append(db.size())
          .append('\n')
          .append("range=")
          .append(firstNo)
          .append("..")
          .append(tip.map(Block::blockNumber).orElse(-1L))
          .append('\n');

      ImmutableDbBackfill.BlockDecoder decoder = MultiEraBlockDecoder.allEras();
      for (Target target : TARGETS) {
        probeTarget(report, db, decoder, target);
      }
    }
    return report.toString();
  }

  static void validateDiagnosticReport(String report) {
    int targetSections = 0;
    int presentTargets = 0;
    int positiveWingRows = 0;
    for (String line : report.split("\\R")) {
      if (line.startsWith("[target ")) {
        targetSections++;
      } else if (line.equals("target_tx_present=true")) {
        presentTargets++;
      } else if (line.equals("target_tx_present=false")) {
        throw new IllegalStateException("WingRiders probe target transaction missing");
      } else if (line.startsWith("with_replay_index_wingriders_pool_rows=")) {
        long rows = Long.parseLong(line.substring(line.indexOf('=') + 1));
        if (rows <= 0) {
          throw new IllegalStateException("WingRiders probe replay index produced zero pool rows");
        }
        positiveWingRows++;
      }
    }
    if (targetSections != TARGETS.size() || presentTargets != TARGETS.size()) {
      throw new IllegalStateException(
          "WingRiders probe did not confirm every known target transaction: targets="
              + targetSections
              + " present="
              + presentTargets
              + " expected="
              + TARGETS.size());
    }
    if (positiveWingRows != TARGETS.size()) {
      throw new IllegalStateException(
          "WingRiders probe did not produce positive replay-index pool rows for every target: rows="
              + positiveWingRows
              + " expected="
              + TARGETS.size());
    }
  }

  private static void probeTarget(
      StringBuilder report,
      SettledBlockReader db,
      ImmutableDbBackfill.BlockDecoder decoder,
      Target target) {
    report
        .append("\n[target ")
        .append(target.name())
        .append("]\n")
        .append("expected_block_no=")
        .append(target.blockNo())
        .append('\n')
        .append("expected_block_hash=")
        .append(target.blockHashHex())
        .append('\n')
        .append("expected_tx_id=")
        .append(target.txIdHex())
        .append('\n');

    OptionalLong byHash = db.blockNumber(HEX.parseHex(target.blockHashHex()));
    report
        .append("block_hash_lookup=")
        .append(byHash.isPresent() ? byHash.getAsLong() : "missing")
        .append('\n');
    Optional<Block> stored = db.read(target.blockNo());
    if (stored.isEmpty()) {
      report.append("block_at_number=missing\n");
      return;
    }

    Block sb = stored.get();
    report
        .append("block_at_number=present\n")
        .append("actual_block_hash=")
        .append(HEX.formatHex(sb.point().hash()))
        .append('\n')
        .append("actual_slot=")
        .append(sb.point().slot())
        .append('\n')
        .append("block_hash_matches_expected=")
        .append(Arrays.equals(sb.point().hash(), HEX.parseHex(target.blockHashHex())))
        .append('\n');

    Optional<IngestBlock> decoded = decoder.decode(sb);
    if (decoded.isEmpty()) {
      report.append("decoded=false\n");
      return;
    }
    IngestBlock block = decoded.get();
    report
        .append("decoded=true\n")
        .append("tx_count=")
        .append(block.transactions().size())
        .append('\n');

    InMemoryIndex replayIndex = new InMemoryIndex();
    replayIndex.apply(block);
    summarizeRows(report, "without_replay_index", block, null);
    summarizeRows(report, "with_replay_index", block, replayIndex);

    boolean found = false;
    for (int i = 0; i < block.transactions().size(); i++) {
      BlockTransaction btx = block.transactions().get(i);
      String txId = HEX.formatHex(btx.tx().txId());
      if (!txId.equals(target.txIdHex())) {
        continue;
      }
      found = true;
      report
          .append("target_tx_present=true\n")
          .append("target_tx_index=")
          .append(i)
          .append('\n')
          .append("target_tx_valid=")
          .append(btx.valid())
          .append('\n')
          .append("target_tx_inputs=")
          .append(btx.tx().inputs().size())
          .append('\n')
          .append("target_tx_outputs=")
          .append(btx.tx().outputs().size())
          .append('\n')
          .append("target_tx_witness_datums=")
          .append(btx.witnessSet() == null ? 0 : btx.witnessSet().plutusDatums().size())
          .append('\n');
      probeOutputs(report, block, btx, replayIndex);
    }
    if (!found) {
      report.append("target_tx_present=false\n");
      report.append("block_tx_ids=");
      for (int i = 0; i < block.transactions().size(); i++) {
        if (i > 0) {
          report.append(',');
        }
        report.append(HEX.formatHex(block.transactions().get(i).tx().txId()));
      }
      report.append('\n');
    }
  }

  private static void summarizeRows(
      StringBuilder report, String label, IngestBlock block, QueryIndex datumIndex) {
    Map<String, PoolState> pools = Pools.latestPerPool(block, DexRegistry.mainnet(), datumIndex);
    report.append(label).append("_pool_rows=").append(pools.size()).append('\n');
    long wingPools = pools.values().stream().filter(p -> p.dex() == Dex.WINGRIDERS_V2).count();
    report.append(label).append("_wingriders_pool_rows=").append(wingPools).append('\n');
    pools.values().stream()
        .filter(p -> p.dex() == Dex.WINGRIDERS_V2)
        .forEach(
            p ->
                report
                    .append(label)
                    .append("_wingriders_pool=")
                    .append(p.poolId())
                    .append(" tx=")
                    .append(p.txId())
                    .append(" reserve_a=")
                    .append(p.reserveA())
                    .append(" reserve_b=")
                    .append(p.reserveB())
                    .append('\n'));
  }

  private static void probeOutputs(
      StringBuilder report, IngestBlock block, BlockTransaction blockTx, QueryIndex replayIndex) {
    LedgerIndexingProjection.IndexingView indexing =
        LedgerIndexingProjection.fromBlockTransaction(blockTx);
    LedgerTransactionProjection.TransactionView projected = indexing.transaction();
    for (int i = 0; i < indexing.declared().outputs().size(); i++) {
      int outputIndex = i;
      LedgerIndexingProjection.Output projectedOutput = indexing.declared().outputs().get(i);
      MultiAsset value = LedgerValueAdapter.multiAsset(projectedOutput.value());
      String paymentCredential =
          CardanoAddress.paymentCredentialHex(projectedOutput.address()).orElse("");
      boolean hasWingPolicy =
          value.quantities().keySet().stream()
              .anyMatch(WingRidersV2ImmutableDbProbeMain::isWingLiquidityPolicy);
      Optional<String> poolId = DEF.poolIdOf(value);
      boolean candidate =
          hasWingPolicy
              || WingRidersV2.POOL_CRED_HEX.equals(paymentCredential)
              || WingRidersV2.REQUEST_CRED_HEX.equals(paymentCredential)
              || poolId.isPresent();
      if (!candidate) {
        continue;
      }

      byte[] directDatum = directDatum(projectedOutput);
      byte[] resolvedDatum = resolvedDatum(projectedOutput, replayIndex);
      Optional<PoolState> directPool =
          DEF.decodePool(
              value,
              projectedOutput.value().lovelace(),
              directDatum,
              projectedOutput.address(),
              block.slot(),
              block.blockNo(),
              HEX.formatHex(projected.txId()));
      Optional<PoolState> resolvedPool =
          DEF.decodePool(
              value,
              projectedOutput.value().lovelace(),
              resolvedDatum,
              projectedOutput.address(),
              block.slot(),
              block.blockNo(),
              HEX.formatHex(projected.txId()));

      report
          .append("output#")
          .append(i)
          .append("_candidate=true\n")
          .append("output#")
          .append(i)
          .append("_payment_credential=")
          .append(paymentCredential)
          .append('\n')
          .append("output#")
          .append(i)
          .append("_is_pool_credential=")
          .append(WingRidersV2.POOL_CRED_HEX.equals(paymentCredential))
          .append('\n')
          .append("output#")
          .append(i)
          .append("_is_request_credential=")
          .append(WingRidersV2.REQUEST_CRED_HEX.equals(paymentCredential))
          .append('\n')
          .append("output#")
          .append(i)
          .append("_coin=")
          .append(projectedOutput.value().lovelace())
          .append('\n')
          .append("output#")
          .append(i)
          .append("_asset_count=")
          .append(value.quantities().size())
          .append('\n')
          .append("output#")
          .append(i)
          .append("_wing_policy_assets=")
          .append(wingPolicyAssets(value))
          .append('\n')
          .append("output#")
          .append(i)
          .append("_pool_id=")
          .append(poolId.orElse(""))
          .append('\n')
          .append("output#")
          .append(i)
          .append("_datum=")
          .append(datumSummary(projectedOutput.datum()))
          .append('\n')
          .append("output#")
          .append(i)
          .append("_direct_datum_bytes=")
          .append(directDatum == null ? 0 : directDatum.length)
          .append('\n')
          .append("output#")
          .append(i)
          .append("_resolved_datum_bytes=")
          .append(resolvedDatum == null ? 0 : resolvedDatum.length)
          .append('\n')
          .append("output#")
          .append(i)
          .append("_decode_direct=")
          .append(directPool.isPresent())
          .append('\n')
          .append("output#")
          .append(i)
          .append("_decode_resolved=")
          .append(resolvedPool.isPresent())
          .append('\n');
      resolvedPool.ifPresent(
          p ->
              report
                  .append("output#")
                  .append(outputIndex)
                  .append("_resolved_reserves=")
                  .append(p.reserveA())
                  .append(',')
                  .append(p.reserveB())
                  .append('\n'));
    }
  }

  private static byte[] directDatum(LedgerIndexingProjection.Output output) {
    return output
        .datum()
        .filter(LedgerIndexingProjection.InlineDatum.class::isInstance)
        .map(LedgerIndexingProjection.InlineDatum.class::cast)
        .map(LedgerIndexingProjection.InlineDatum::cbor)
        .orElse(null);
  }

  private static byte[] resolvedDatum(
      LedgerIndexingProjection.Output output, QueryIndex index) {
    if (output.datum().isEmpty()) {
      return null;
    }
    return switch (output.datum().orElseThrow()) {
      case LedgerIndexingProjection.InlineDatum inline -> inline.cbor();
      case LedgerIndexingProjection.DatumHash hash ->
          index
              .datum(hash.hash())
              .filter(bytes -> Arrays.equals(Blake2b.hash256(bytes), hash.hash()))
              .orElse(null);
    };
  }

  private static String datumSummary(Optional<LedgerIndexingProjection.OutputDatum> datum) {
    if (datum.isEmpty()) {
      return "none";
    }
    return switch (datum.orElseThrow()) {
      case LedgerIndexingProjection.InlineDatum inline ->
          "inline:" + inline.cbor().length + ":" + HEX.formatHex(inline.hash());
      case LedgerIndexingProjection.DatumHash hash -> "hash:" + HEX.formatHex(hash.hash());
    };
  }

  private static String wingPolicyAssets(MultiAsset value) {
    return value.quantities().entrySet().stream()
        .filter(e -> isWingLiquidityPolicy(e.getKey()))
        .sorted(Comparator.comparing(e -> e.getKey().toString()))
        .map(e -> HEX.formatHex(e.getKey().assetName()) + "=" + e.getValue())
        .reduce((a, b) -> a + "," + b)
        .orElse("");
  }

  private static boolean isWingLiquidityPolicy(AssetId asset) {
    return Arrays.equals(asset.policyId(), WingRidersV2.LIQUIDITY_POLICY);
  }

  private static Map<String, String> parse(String[] args) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String arg : args) {
      int eq = arg.indexOf('=');
      if (eq <= 0 || !arg.startsWith("--")) {
        throw new IllegalArgumentException("expected --key=value, got " + arg);
      }
      out.put(arg.substring(0, eq), arg.substring(eq + 1));
    }
    return out;
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return value.trim();
      }
    }
    return "";
  }

  private record Target(String name, long blockNo, String blockHashHex, String txIdHex) {}
}
