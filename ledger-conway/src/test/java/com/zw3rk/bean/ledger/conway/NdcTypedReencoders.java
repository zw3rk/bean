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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript;
import java.util.List;

/**
 * Test-scope re-encoders of the typed objects bean's production decoders build for the CBOR
 * dataset's decode-only rules (NDC #15). Each one serialises the DECODED TYPED OBJECT field by
 * field, the way the reference's {@code EncCBOR} instance serialises its Haskell value, and never
 * echoes the sample bytes. They exist only to measure bean against the dataset's {@code
 * .expected.cbor}; nothing in production calls them, and bean's forwarding path still uses the wire
 * bytes it received.
 *
 * <h2>Which upstream types are memoised</h2>
 *
 * Citations are {@code cardano-ledger a8202cd7f3}.
 *
 * <ul>
 *   <li>{@code TxIn} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/TxIn.hs:120-124}), {@code
 *       DRep} ({@code DRep.hs:74-88}), the Conway certificates ({@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:490-536} delegation, {@code :646-665}
 *       governance), {@code VotingProcedure} ({@code Conway/Governance/Procedures.hs:500-505}) with
 *       its {@code Anchor} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:1013-
 *       1018}), and {@code AlonzoScript} ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/
 *       Scripts.hs:718-726}) are <b>not</b> memoised: the reference builds a fresh encoding from
 *       the fields. These encoders do the same from bean's typed fields.
 *   <li>{@code Data} ({@code Plutus/Data.hs:111-116}; {@code MemoBytes/Internal.hs:167-171}),
 *       {@code BinaryData} ({@code Plutus/Data.hs:217-218}, {@code encodeTag 24 <> encCBOR sbs} of
 *       the bytes it decoded) and {@code Timelock} ({@code Allegra/Scripts.hs:253}) <b>are</b>
 *       memoised: the reference re-emits the bytes it decoded. Where such an item sits inside a
 *       record, the record is rebuilt from fields and the item is the verbatim slice bean's decoder
 *       retained ({@code Redeemer.redeemerCbor}, {@code OutputDatum.inline}, both read by {@code
 *       readRawItem} / {@code readCborInCbor} and consumed by production: the script arguments of
 *       {@code ScriptContextBuilder}, the datum hash of {@code LedgerIndexingProjection}). A
 *       reference script's native part is not spliced: it is encoded from the typed {@link
 *       NativeScript} tree.
 * </ul>
 *
 * <p>The dataset's normaliser (indefinite to definite containers, chunked strings, integer heads,
 * bignum folding) is applied by the harness to the output of these encoders before it is compared
 * with the expected bytes, as it is to every non-hashed rule.
 *
 * <p>An arm bean's typed object cannot represent faithfully throws {@link IllegalStateException}
 * (the mapping reports it as a re-encoding refusal, a non-pass), never guesses.
 */
final class NdcTypedReencoders {

  private NdcTypedReencoders() {}

  /** Bound on the nesting of a native script tree: a test-scope guard against a stack overflow. */
  private static final int MAX_NATIVE_DEPTH = 256;

  /** {@code TxIn = [tx_id : bytes, index : uint]} (TxIn.hs:120-124; {@code TxIx} is a Word16). */
  static byte[] transactionInput(Transaction.Input input) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeBytes(input.txId());
    w.writeUInt(input.index());
    return w.toByteArray();
  }

  /**
   * {@code DRep}: {@code [0, key_hash]}, {@code [1, script_hash]}, {@code [2]} (always abstain),
   * {@code [3]} (always no confidence) (DRep.hs:74-88).
   */
  static byte[] drep(Cert.DRep drep) {
    CborWriter w = new CborWriter();
    writeDRep(w, drep);
    return w.toByteArray();
  }

  /** {@code voting_procedure = [vote, anchor / nil]} (Procedures.hs:500-505). */
  static byte[] votingProcedure(Governance.Vote vote, Cert.Anchor anchor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeUInt(vote.ordinal()); // NO 0, YES 1, ABSTAIN 2: encodeEnum on Vote (Procedures.hs:428)
    writeAnchorOrNil(w, anchor);
    return w.toByteArray();
  }

  /**
   * {@code datum_option = [0, hash32] / [1, #6.24(bytes .cbor plutus_data)]} (Plutus/Data.hs:297-
   * 301). The inline bytes are the {@code BinaryData} bytes bean retained.
   */
  static byte[] datumOption(Transaction.Output.OutputDatum datum) {
    CborWriter w = new CborWriter();
    if (datum == null || (datum.hash() == null) == (datum.inline() == null)) {
      throw new IllegalStateException("a datum_option holds exactly one of hash and inline");
    }
    w.writeArrayHeader(2);
    if (datum.hash() != null) {
      w.writeUInt(0);
      w.writeBytes(datum.hash());
    } else {
      w.writeUInt(1);
      w.writeCborInCbor(datum.inline());
    }
    return w.toByteArray();
  }

  /**
   * {@code script = [0, native_script] / [1 | 2 | 3 | 4, plutus_bytes]} (Alonzo/Scripts.hs:709-
   * 726), from the typed reference script of an output.
   */
  static byte[] script(Transaction.Output output) {
    PlutusScript plutus = output.referenceScript();
    WitnessSet.NativeScriptWitness nativeScript = output.referenceNativeScript();
    if ((plutus == null) == (nativeScript == null)) {
      throw new IllegalStateException(
          "the output holds "
              + (plutus == null ? "no typed reference script" : "two reference scripts"));
    }
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    if (plutus != null) {
      w.writeUInt(plutus.language().ordinal() + 1L); // V1 1 .. V4 4
      w.writeBytes(plutus.cbor());
    } else {
      w.writeUInt(0);
      writeNative(w, nativeScript.script(), 0);
    }
    return w.toByteArray();
  }

  /**
   * One redeemer {@code [tag, index, plutus_data, [mem, steps]]}. The record is built from fields
   * ({@code ConwaySingleRedeemer}, the dataset tool's own type, {@code LedgerRules.hs:93-96}); the
   * {@code plutus_data} is the {@code Data} item as bean retained it (memoised upstream).
   */
  static byte[] redeemer(WitnessSet.Redeemer redeemer) {
    if (redeemer.redeemerCbor() == null) {
      throw new IllegalStateException("the redeemer retained no plutus_data item");
    }
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4);
    w.writeUInt(redeemer.tag().ordinal()); // Conway purpose tags 0 .. 5 (Conway/Scripts.hs:280-285)
    w.writeUInt(redeemer.index() & 0xffffffffL); // a Word32, held in a signed int
    w.writeEncoded(redeemer.redeemerCbor());
    w.writeArrayHeader(2);
    w.writeUInt(redeemer.exUnitsMem());
    w.writeUInt(redeemer.exUnitsSteps());
    return w.toByteArray();
  }

  /**
   * One certificate, from bean's typed {@link Cert} (Conway/TxCert.hs:490-536, :646-665). Refused
   * for the arms the typed object cannot carry: a pool registration (the margin is a {@code
   * double}, the relays are strings), a committee resignation (tag 15) and a DRep update (tag 18)
   * (the typed {@link Cert.ResignColdCommittee} and {@link Cert.UpdateDRep} have no anchor field:
   * the decoder, {@code ConwayTx.java:1277-1297}, reads that slot and drops it, while the reference
   * keeps a {@code StrictMaybe Anchor}, {@code TxCert.hs:655-676}), and a Leios key registration
   * (not a Conway certificate). Writing a {@code nil} for the dropped anchor would be right only
   * when the sample's anchor happens to be nil and would not come from anything bean decoded, so
   * those arms are not re-encoded; the report counts them as non-passes (class a: the typed
   * certificate needs an optional anchor).
   */
  static byte[] certificate(Cert cert) {
    CborWriter w = new CborWriter();
    switch (cert) {
      case Cert.RegStaking c -> {
        if (c.deposit().isPresent()) { // ConwayRegCert cred (SJust deposit)
          head(w, 3, 7);
          writeCredential(w, c.stake());
          w.writeUInt(c.deposit().getAsLong());
        } else {
          head(w, 2, 0);
          writeCredential(w, c.stake());
        }
      }
      case Cert.UnRegStaking c -> {
        if (c.refund().isPresent()) {
          head(w, 3, 8);
          writeCredential(w, c.stake());
          w.writeUInt(c.refund().getAsLong());
        } else {
          head(w, 2, 1);
          writeCredential(w, c.stake());
        }
      }
      case Cert.DelegStaking c -> {
        switch (c.delegatee()) {
          case Cert.Delegatee.Stake d -> {
            head(w, 3, 2);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
          }
          case Cert.Delegatee.Vote d -> {
            head(w, 3, 9);
            writeCredential(w, c.stake());
            writeDRep(w, d.drep());
          }
          case Cert.Delegatee.StakeVote d -> {
            head(w, 4, 10);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
            writeDRep(w, d.drep());
          }
        }
      }
      case Cert.RegDeleg c -> {
        switch (c.delegatee()) {
          case Cert.Delegatee.Stake d -> {
            head(w, 4, 11);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
          }
          case Cert.Delegatee.Vote d -> {
            head(w, 4, 12);
            writeCredential(w, c.stake());
            writeDRep(w, d.drep());
          }
          case Cert.Delegatee.StakeVote d -> {
            head(w, 5, 13);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
            writeDRep(w, d.drep());
          }
        }
        w.writeUInt(c.deposit());
      }
      case Cert.AuthHotCommittee c -> {
        head(w, 3, 14);
        writeCredential(w, c.cold());
        writeCredential(w, c.hot());
      }
      case Cert.ResignColdCommittee c ->
          throw new IllegalStateException(
              "bean's typed ResignColdCommittee drops the anchor; it cannot reproduce tag 15");
      case Cert.RegDRep c -> {
        head(w, 4, 16);
        writeCredential(w, c.drep());
        w.writeUInt(c.deposit());
        writeAnchorOrNil(w, c.anchor().orElse(null));
      }
      case Cert.UnRegDRep c -> {
        head(w, 3, 17);
        writeCredential(w, c.drep());
        w.writeUInt(c.refund());
      }
      case Cert.UpdateDRep c ->
          throw new IllegalStateException(
              "bean's typed UpdateDRep drops the anchor; it cannot reproduce tag 18");
      case Cert.PoolRegister c ->
          throw new IllegalStateException(
              "bean's typed PoolRegister keeps the margin as a double and the relays as strings;"
                  + " it cannot reproduce the certificate's bytes");
      case Cert.PoolRetire c -> {
        head(w, 3, 4);
        w.writeBytes(c.poolId());
        w.writeUInt(c.epoch());
      }
      case Cert.LeiosKeyRegister c ->
          throw new IllegalStateException("tag 19 is not a Conway certificate");
    }
    return w.toByteArray();
  }

  // ---- shared pieces -----------------------------------------------------------------------

  /** The array header of a certificate of {@code size} elements and its tag. */
  private static void head(CborWriter w, int size, int tag) {
    w.writeArrayHeader(size);
    w.writeUInt(tag);
  }

  /** {@code credential = [0, key_hash] / [1, script_hash]}. */
  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2);
    w.writeUInt(c.isScript() ? 1 : 0);
    w.writeBytes(c.hash());
  }

  private static void writeDRep(CborWriter w, Cert.DRep drep) {
    switch (drep) {
      case Cert.DRep.Cred c -> {
        w.writeArrayHeader(2);
        w.writeUInt(c.credential().isScript() ? 1 : 0);
        w.writeBytes(c.credential().hash());
      }
      case Cert.DRep.AlwaysAbstain a -> {
        w.writeArrayHeader(1);
        w.writeUInt(2);
      }
      case Cert.DRep.AlwaysNoConfidence a -> {
        w.writeArrayHeader(1);
        w.writeUInt(3);
      }
    }
  }

  /** {@code anchor / nil}; {@code anchor = [url : text, data_hash : bytes]}. */
  private static void writeAnchorOrNil(CborWriter w, Cert.Anchor anchor) {
    if (anchor == null) {
      w.writeNull();
      return;
    }
    w.writeArrayHeader(2);
    w.writeText(anchor.url());
    w.writeBytes(anchor.hash());
  }

  /** The Conway timelock tree, one constructor at a time ({@code Allegra/Scripts.hs:223-232}). */
  private static void writeNative(CborWriter w, NativeScript script, int depth) {
    if (depth > MAX_NATIVE_DEPTH) {
      throw new IllegalStateException("native script nested deeper than " + MAX_NATIVE_DEPTH);
    }
    switch (script) {
      case NativeScript.Signature s -> {
        w.writeArrayHeader(2);
        w.writeUInt(0);
        w.writeBytes(s.keyHash());
      }
      case NativeScript.All a -> writeNativeList(w, 1, a.scripts(), depth);
      case NativeScript.Any a -> writeNativeList(w, 2, a.scripts(), depth);
      case NativeScript.MOf m -> {
        w.writeArrayHeader(3);
        w.writeUInt(3);
        w.writeInt(m.required()); // RequireMOf !Int: signed
        writeNativeScripts(w, m.scripts(), depth);
      }
      case NativeScript.InvalidBefore b -> {
        w.writeArrayHeader(2);
        w.writeUInt(4);
        w.writeUInt(b.slot()); // SlotNo: Word64
      }
      case NativeScript.InvalidHereafter h -> {
        w.writeArrayHeader(2);
        w.writeUInt(5);
        w.writeUInt(h.slot());
      }
      case NativeScript.RequireGuard g ->
          throw new IllegalStateException("the guard script (tag 6) is Dijkstra only");
    }
  }

  private static void writeNativeList(
      CborWriter w, int tag, List<NativeScript> scripts, int depth) {
    w.writeArrayHeader(2);
    w.writeUInt(tag);
    writeNativeScripts(w, scripts, depth);
  }

  private static void writeNativeScripts(CborWriter w, List<NativeScript> scripts, int depth) {
    w.writeArrayHeader(scripts.size());
    for (NativeScript s : scripts) {
      writeNative(w, s, depth + 1);
    }
  }
}
