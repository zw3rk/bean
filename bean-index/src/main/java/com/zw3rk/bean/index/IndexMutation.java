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
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerTransactionProjection;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Ordered storage-neutral mutations produced from one decoded block. */
public sealed interface IndexMutation
    permits IndexMutation.PutTx,
        IndexMutation.PutMetadata,
        IndexMutation.PutDatum,
        IndexMutation.PutScript,
        IndexMutation.CreateOutput,
        IndexMutation.SpendOutput,
        IndexMutation.ApplyMint,
        IndexMutation.PutAccountUpdate,
        IndexMutation.PutBlockProtocol {

  /**
   * Adapt one supported provider output at the index-mutation ownership boundary.
   *
   * <p>The index still stores its historical {@link MultiAsset} value internally. Keeping that
   * conversion here prevents transaction projectors from depending on the private ledger value
   * model while the broader index-value migration remains outstanding.
   */
  static CreateOutput createProjectedOutput(
      OutputRef ref,
      int transactionIndex,
      LedgerIndexingProjection.Output output,
      Match.DatumRef datum,
      IndexPoint createdAt) {
    Objects.requireNonNull(output, "output");
    byte[] scriptHash =
        output.referenceScript().map(LedgerIndexingProjection.Script::hash).orElse(null);
    return new CreateOutput(
        Match.created(
            ref,
            transactionIndex,
            output.address(),
            output.value().lovelace(),
            projectedAssets(output.value()),
            datum,
            scriptHash,
            createdAt));
  }

  /** Adapt one supported mint asset into the index's historical mutation value. */
  static ApplyMint applyProjectedMint(
      LedgerTransactionProjection.Asset asset, long slot, byte[] transactionId) {
    Objects.requireNonNull(asset, "asset");
    return new ApplyMint(
        new AssetId(asset.policyId(), asset.assetName()), asset.quantity(), slot, transactionId);
  }

  /** Adapt one supported stake-account change into the index's historical mutation value. */
  static PutAccountUpdate putProjectedStakeChange(
      LedgerIndexingProjection.StakeChange change, long slot, byte[] transactionId) {
    Objects.requireNonNull(change, "change");
    byte type =
        switch (change.kind()) {
          case REGISTER -> 0;
          case DEREGISTER -> 1;
          case DELEGATE -> 2;
        };
    LedgerIndexingProjection.Credential projected = change.credential();
    Credential credential = new Credential(projected.script(), projected.hash());
    byte[] target =
        change.pool().map(LedgerIndexingProjection.Pool::id).orElseGet(() -> new byte[0]);
    return new PutAccountUpdate(credential, type, slot, transactionId, target);
  }

  private static MultiAsset projectedAssets(LedgerTransactionProjection.Value value) {
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
    for (LedgerTransactionProjection.Asset asset : value.assets()) {
      AssetId id = new AssetId(asset.policyId(), asset.assetName());
      if (quantities.put(id, asset.quantity()) != null) {
        throw new IllegalArgumentException("duplicate projected asset " + id);
      }
    }
    return new MultiAsset(quantities);
  }

  record PutTx(byte[] txId, TxRecord record) implements IndexMutation {
    public PutTx {
      Objects.requireNonNull(txId, "txId");
      Objects.requireNonNull(record, "record");
      txId = txId.clone();
    }

    @Override
    public byte[] txId() {
      return txId.clone();
    }
  }

  record PutMetadata(long slot, MetadataEntry entry) implements IndexMutation {
    public PutMetadata {
      Objects.requireNonNull(entry, "entry");
    }
  }

  record PutDatum(byte[] hash, byte[] datum) implements IndexMutation {
    public PutDatum {
      Objects.requireNonNull(hash, "hash");
      Objects.requireNonNull(datum, "datum");
      hash = hash.clone();
      datum = datum.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public byte[] datum() {
      return datum.clone();
    }
  }

  record PutScript(byte[] hash, ScriptEntry entry) implements IndexMutation {
    public PutScript {
      Objects.requireNonNull(hash, "hash");
      Objects.requireNonNull(entry, "entry");
      hash = hash.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  record CreateOutput(Match match) implements IndexMutation {
    public CreateOutput {
      Objects.requireNonNull(match, "match");
    }
  }

  record SpendOutput(
      OutputRef ref, IndexPoint point, byte[] spendingTxId, int inputIndex, byte[] redeemer)
      implements IndexMutation {
    public SpendOutput {
      Objects.requireNonNull(ref, "ref");
      Objects.requireNonNull(point, "point");
      Objects.requireNonNull(spendingTxId, "spendingTxId");
      if (inputIndex < 0) {
        throw new IllegalArgumentException("inputIndex must be non-negative: " + inputIndex);
      }
      spendingTxId = spendingTxId.clone();
      redeemer = redeemer == null ? null : redeemer.clone();
    }

    @Override
    public byte[] spendingTxId() {
      return spendingTxId.clone();
    }

    @Override
    public byte[] redeemer() {
      return redeemer == null ? null : redeemer.clone();
    }
  }

  /**
   * A mint/burn of {@code asset} by signed {@code quantity}, in the tx {@code txId} at {@code
   * slot}. {@code txId} backs the per-event asset mint-history (Koios {@code asset_history}); it is
   * defensively copied.
   */
  record ApplyMint(AssetId asset, BigInteger quantity, long slot, byte[] txId)
      implements IndexMutation {
    public ApplyMint {
      Objects.requireNonNull(asset, "asset");
      Objects.requireNonNull(quantity, "quantity");
      txId = txId == null ? new byte[0] : txId.clone();
    }

    /** The minting tx id. <b>Returns a copy.</b> */
    @Override
    public byte[] txId() {
      return txId.clone();
    }
  }

  /**
   * One stake-account update event (Koios {@code account_updates}) from a certificate: {@code type}
   * (0 registration, 1 deregistration, 2 delegation), the slot, the tx, and the {@code target} pool
   * id for a delegation (empty otherwise). byte[]s are defensively copied.
   */
  record PutAccountUpdate(Credential stake, byte type, long slot, byte[] txId, byte[] target)
      implements IndexMutation {
    public PutAccountUpdate {
      Objects.requireNonNull(stake, "stake");
      txId = txId == null ? new byte[0] : txId.clone();
      target = target == null ? new byte[0] : target.clone();
    }

    /** The tx id. <b>Returns a copy.</b> */
    @Override
    public byte[] txId() {
      return txId.clone();
    }

    /** The delegation target pool id (empty for non-delegation). <b>Returns a copy.</b> */
    @Override
    public byte[] target() {
      return target.clone();
    }
  }

  /**
   * One block's header protocol version (Koios {@code epoch_block_protocols}), emitted once per
   * block whose version was captured at ingest (the live-follow path).
   */
  record PutBlockProtocol(long slot, int major, int minor) implements IndexMutation {}
}
