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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** Converts decoded blocks to ordered storage-neutral index mutations. */
public final class BlockProjector {

  private static final HexFormat HEX = HexFormat.of();

  private BlockProjector() {}

  public static List<IndexMutation> project(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    List<IndexMutation> output = new ArrayList<>();
    if (block.hasProtoVersion()) {
      output.add(
          new IndexMutation.PutBlockProtocol(block.slot(), block.protoMajor(), block.protoMinor()));
    }
    List<BlockTransaction> transactions = block.transactions();
    for (int index = 0; index < transactions.size(); index++) {
      projectTransaction(output, transactions.get(index), block.point(), block.blockNo(), index);
    }
    return List.copyOf(output);
  }

  private static void projectTransaction(
      List<IndexMutation> output,
      BlockTransaction blockTransaction,
      IndexPoint point,
      long blockNumber,
      int blockIndex) {
    LedgerIndexingProjection.IndexingView projected =
        LedgerIndexingProjection.fromComponents(
            blockTransaction.bodyBytes(),
            blockTransaction.witnessBytes(),
            blockTransaction.valid(),
            blockTransaction.auxBytes());
    byte[] transactionId = projected.transaction().txId();

    output.add(
        new IndexMutation.PutTx(transactionId, new TxRecord(point, blockNumber, blockIndex)));
    byte[] auxiliaryData = projected.transaction().components().auxiliaryDataCbor();
    if (auxiliaryData != null) {
      output.add(
          new IndexMutation.PutMetadata(
              point.slot(), new MetadataEntry(HEX.formatHex(transactionId), auxiliaryData)));
    }
    projectArtifacts(output, projected.artifacts());

    List<LedgerIndexingProjection.Spend> spends = projected.effects().spends();
    for (int inputIndex = 0; inputIndex < spends.size(); inputIndex++) {
      LedgerIndexingProjection.Spend spend = spends.get(inputIndex);
      output.add(
          new IndexMutation.SpendOutput(
              new OutputRef(spend.input().txId(), spend.input().index()),
              point,
              transactionId,
              inputIndex,
              spend.redeemer().map(LedgerIndexingProjection.Redeemer::cbor).orElse(null)));
    }

    for (LedgerIndexingProjection.CreatedOutput created : projected.effects().createdOutputs()) {
      projectCreatedOutput(output, transactionId, blockIndex, created, point);
    }
    for (var mint : projected.effects().mint()) {
      output.add(IndexMutation.applyProjectedMint(mint, point.slot(), transactionId));
    }
    for (LedgerIndexingProjection.StakeChange change : projected.effects().stakeChanges()) {
      output.add(IndexMutation.putProjectedStakeChange(change, point.slot(), transactionId));
    }
  }

  private static void projectArtifacts(
      List<IndexMutation> output, LedgerIndexingProjection.WitnessArtifacts artifacts) {
    for (LedgerIndexingProjection.Datum datum : artifacts.datums()) {
      output.add(new IndexMutation.PutDatum(datum.hash(), datum.cbor()));
    }
    projectScripts(output, artifacts.scripts(), LedgerIndexingProjection.ScriptLanguage.PLUTUS_V1);
    projectScripts(output, artifacts.scripts(), LedgerIndexingProjection.ScriptLanguage.PLUTUS_V2);
    projectScripts(output, artifacts.scripts(), LedgerIndexingProjection.ScriptLanguage.PLUTUS_V3);
    projectScripts(output, artifacts.scripts(), LedgerIndexingProjection.ScriptLanguage.NATIVE);
  }

  private static void projectScripts(
      List<IndexMutation> output,
      List<LedgerIndexingProjection.Script> scripts,
      LedgerIndexingProjection.ScriptLanguage language) {
    for (LedgerIndexingProjection.Script script : scripts) {
      if (script.language() == language) {
        output.add(
            new IndexMutation.PutScript(
                script.hash(), new ScriptEntry(scriptLanguage(language), script.cbor())));
      }
    }
  }

  private static void projectCreatedOutput(
      List<IndexMutation> mutations,
      byte[] transactionId,
      int blockIndex,
      LedgerIndexingProjection.CreatedOutput created,
      IndexPoint point) {
    LedgerIndexingProjection.Output projected = created.output();
    Match.DatumRef datum = datumOf(mutations, projected.datum().orElse(null));
    projected
        .referenceScript()
        .ifPresent(
            script ->
                mutations.add(
                    new IndexMutation.PutScript(
                        script.hash(),
                        new ScriptEntry(scriptLanguage(script.language()), script.cbor()))));
    mutations.add(
        IndexMutation.createProjectedOutput(
            new OutputRef(transactionId, created.index()), blockIndex, projected, datum, point));
  }

  private static Match.DatumRef datumOf(
      List<IndexMutation> output, LedgerIndexingProjection.OutputDatum datum) {
    return switch (datum) {
      case null -> Match.DatumRef.NONE;
      case LedgerIndexingProjection.DatumHash hash -> Match.DatumRef.ofHash(hash.hash());
      case LedgerIndexingProjection.InlineDatum inline -> {
        output.add(new IndexMutation.PutDatum(inline.hash(), inline.cbor()));
        yield Match.DatumRef.ofInline(inline.hash(), inline.cbor());
      }
    };
  }

  private static String scriptLanguage(LedgerIndexingProjection.ScriptLanguage language) {
    return switch (language) {
      case NATIVE -> ScriptEntry.NATIVE;
      case PLUTUS_V1 -> ScriptEntry.PLUTUS_V1;
      case PLUTUS_V2 -> ScriptEntry.PLUTUS_V2;
      case PLUTUS_V3 -> ScriptEntry.PLUTUS_V3;
    };
  }
}
