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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Converts decoded blocks to ordered storage-neutral index mutations. */
public final class BlockProjector {

  private static final HexFormat HEX = HexFormat.of();

  private BlockProjector() {}

  public static List<IndexMutation> project(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    List<IndexMutation> out = new ArrayList<>();
    // Block-level: the header protocol version (Koios epoch_block_protocols), when captured at ingest.
    if (block.hasProtoVersion()) {
      out.add(new IndexMutation.PutBlockProtocol(block.slot(), block.protoMajor(), block.protoMinor()));
    }
    List<BlockTransaction> txs = block.transactions();
    for (int i = 0; i < txs.size(); i++) {
      projectTx(out, txs.get(i), block.point(), block.blockNo(), i);
    }
    return List.copyOf(out);
  }

  private static void projectTx(
      List<IndexMutation> out,
      BlockTransaction btx,
      IndexPoint point,
      long blockNo,
      int blockIndex) {
    Transaction tx = btx.tx();
    byte[] txId = tx.txId();
    String txIdHex = HEX.formatHex(txId);

    out.add(new IndexMutation.PutTx(txId, new TxRecord(point, blockNo, blockIndex)));
    if (btx.auxBytes() != null) {
      out.add(new IndexMutation.PutMetadata(point.slot(), new MetadataEntry(txIdHex, btx.auxBytes())));
    }
    projectWitnessDatumsAndScripts(out, btx.witnessSet());

    if (btx.valid()) {
      List<Transaction.Input> inputs = ScriptContextBuilder.sortedInputs(tx.inputs());
      Map<Integer, byte[]> spendRedeemers = spendRedeemers(btx.witnessSet(), inputs.size());
      for (int k = 0; k < inputs.size(); k++) {
        out.add(
            new IndexMutation.SpendOutput(
                OutputRef.of(inputs.get(k)), point, txId, k, spendRedeemers.get(k)));
      }
      List<Transaction.Output> outputs = tx.outputs();
      for (int j = 0; j < outputs.size(); j++) {
        projectCreateOutput(out, new OutputRef(txId, j), blockIndex, outputs.get(j), point);
      }
      tx.mint()
          .quantities()
          .forEach(
              (asset, qty) -> out.add(new IndexMutation.ApplyMint(asset, qty, point.slot(), txId)));
      projectAccountUpdates(out, tx, point.slot(), txId);
    } else {
      Transaction.Collateral coll = tx.collateral();
      List<Transaction.Input> cin = coll.inputs();
      for (int k = 0; k < cin.size(); k++) {
        out.add(new IndexMutation.SpendOutput(OutputRef.of(cin.get(k)), point, txId, k, null));
      }
      if (coll.returnOutput() != null) {
        projectCreateOutput(
            out, new OutputRef(txId, tx.outputs().size()), blockIndex, coll.returnOutput(), point);
      }
    }
  }

  /**
   * Emit a {@link IndexMutation.PutAccountUpdate} per stake-account certificate (Koios {@code
   * account_updates}): registration / deregistration / delegation. A combined {@code RegDeleg} emits
   * both a registration and a delegation. Pool/DRep/committee certs are not account updates.
   */
  private static void projectAccountUpdates(
      List<IndexMutation> out, Transaction tx, long slot, byte[] txId) {
    for (Cert cert : tx.certificates().certs()) {
      switch (cert) {
        case Cert.RegStaking r ->
            out.add(new IndexMutation.PutAccountUpdate(r.stake(), (byte) 0, slot, txId, new byte[0]));
        case Cert.UnRegStaking u ->
            out.add(new IndexMutation.PutAccountUpdate(u.stake(), (byte) 1, slot, txId, new byte[0]));
        case Cert.DelegStaking d ->
            out.add(
                new IndexMutation.PutAccountUpdate(
                    d.stake(), (byte) 2, slot, txId, poolTarget(d.delegatee())));
        case Cert.RegDeleg rd -> {
          out.add(new IndexMutation.PutAccountUpdate(rd.stake(), (byte) 0, slot, txId, new byte[0]));
          out.add(
              new IndexMutation.PutAccountUpdate(
                  rd.stake(), (byte) 2, slot, txId, poolTarget(rd.delegatee())));
        }
        default -> {
          // pool / DRep / committee certs are not stake-account updates
        }
      }
    }
  }

  /** The pool id a {@code delegatee} delegates stake to, or empty for a vote-only delegation. */
  private static byte[] poolTarget(Cert.Delegatee delegatee) {
    return switch (delegatee) {
      case Cert.Delegatee.Stake s -> s.poolId();
      case Cert.Delegatee.StakeVote sv -> sv.poolId();
      case Cert.Delegatee.Vote ignored -> new byte[0];
    };
  }

  private static void projectCreateOutput(
      List<IndexMutation> out,
      OutputRef ref,
      int blockIndex,
      Transaction.Output txOut,
      IndexPoint point) {
    Match.DatumRef datum = datumOf(out, txOut.datum());
    if (txOut.referenceScript() != null) {
      WitnessSet.PlutusScript rs = txOut.referenceScript();
      out.add(new IndexMutation.PutScript(rs.scriptHash(), new ScriptEntry(plutusLang(rs), rs.cbor())));
    }
    Transaction.Value value = txOut.value();
    out.add(
        new IndexMutation.CreateOutput(
            Match.created(
                ref,
                blockIndex,
                txOut.address(),
                value.coin(),
                value.multiAsset(),
                datum,
                txOut.referenceScriptHash(),
                point)));
  }

  private static Match.DatumRef datumOf(
      List<IndexMutation> out, Transaction.Output.OutputDatum od) {
    if (od == null) {
      return Match.DatumRef.NONE;
    }
    if (od.hash() != null) {
      return Match.DatumRef.ofHash(od.hash());
    }
    byte[] inline = od.inline();
    byte[] hash = Blake2b.hash256(inline);
    out.add(new IndexMutation.PutDatum(hash, inline));
    return Match.DatumRef.ofInline(hash, inline);
  }

  private static void projectWitnessDatumsAndScripts(
      List<IndexMutation> out, WitnessSet wits) {
    for (byte[] datum : wits.plutusDatums()) {
      out.add(new IndexMutation.PutDatum(Blake2b.hash256(datum), datum));
    }
    for (WitnessSet.PlutusScript s : wits.plutusV1Scripts()) {
      out.add(new IndexMutation.PutScript(s.scriptHash(), new ScriptEntry(ScriptEntry.PLUTUS_V1, s.cbor())));
    }
    for (WitnessSet.PlutusScript s : wits.plutusV2Scripts()) {
      out.add(new IndexMutation.PutScript(s.scriptHash(), new ScriptEntry(ScriptEntry.PLUTUS_V2, s.cbor())));
    }
    for (WitnessSet.PlutusScript s : wits.plutusV3Scripts()) {
      out.add(new IndexMutation.PutScript(s.scriptHash(), new ScriptEntry(ScriptEntry.PLUTUS_V3, s.cbor())));
    }
    for (WitnessSet.NativeScriptWitness ns : wits.nativeScripts()) {
      byte[] raw = ns.rawScript();
      if (raw != null) {
        out.add(new IndexMutation.PutScript(ns.scriptHash(), new ScriptEntry(ScriptEntry.NATIVE, raw)));
      }
    }
  }

  private static Map<Integer, byte[]> spendRedeemers(WitnessSet wits, int inputCount) {
    Map<Integer, byte[]> byInput = new HashMap<>();
    for (WitnessSet.Redeemer r : wits.redeemers()) {
      if (r.tag() == WitnessSet.Redeemer.Tag.SPEND
          && r.index() >= 0
          && r.index() < inputCount) {
        byte[] redeemer = redeemerPayload(r);
        if (redeemer != null) {
          byInput.put(r.index(), redeemer);
        }
      }
    }
    return byInput;
  }

  private static byte[] redeemerPayload(WitnessSet.Redeemer r) {
    byte[] redeemer = r.redeemerCbor();
    if (redeemer != null && redeemer.length > 0) {
      return redeemer;
    }
    byte[] datum = r.datum();
    return datum != null && datum.length > 0 ? datum : null;
  }

  private static String plutusLang(WitnessSet.PlutusScript s) {
    return switch (s.language()) {
      case V1 -> ScriptEntry.PLUTUS_V1;
      case V2 -> ScriptEntry.PLUTUS_V2;
      case V3 -> ScriptEntry.PLUTUS_V3;
    };
  }
}
