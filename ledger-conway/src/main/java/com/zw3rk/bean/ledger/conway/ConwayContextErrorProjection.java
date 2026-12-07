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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Conway script-context error discovery and projection, behind {@link HardForkApplyTxErrCodec}'s
 * public facade.
 *
 * <p>The wire codec owns the {@code HardForkApplyTxErr} envelope; this projection owns the
 * separable concern of resolving a phase-2 script-collection failure to its {@code
 * ConwayContextError} bytes: rerunning the V1/V2 script-context feature guard, applying typed
 * exception and language state, parsing diagnostic strings as fallback, rereading transaction body
 * fields, and canonicalizing governance payloads.
 */
final class ConwayContextErrorProjection {

  private ConwayContextErrorProjection() {}

  /**
   * The {@link ConwayApplyTxErr.BadTranslation} a PlutusV1 or V2 script of {@code tx} meets at
   * script collection, when {@code tx} carries a Conway-only body field: the {@code
   * ConwayContextError} {@link ScriptContextBuilder#guardConwayFeaturesForPlutusV1V2} raises, in
   * upstream's bytes. Empty when the guard passes, or when the field to encode cannot be read from
   * {@code rawBody} (null for a transaction held without its bytes).
   *
   * <p>The rule: the PlutusV1 and V2 {@code toPlutusTxInfo} call {@code
   * guardConwayFeaturesForPlutusV1V2} before anything else (cardano-ledger {@code a8202cd7f3}
   * {@code eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:368-397, :423, :467}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :352-381, :405, :442}), and its error is encoded {@code
   * Sum … 11 !> To coin}, {@code 12 !> To votingProcedures}, {@code 13 !> To proposalProcedures},
   * {@code 14 !> To coin} (pin {@code :255-262}; relays {@code :239-246}). The voting procedures
   * are a {@code Map Voter (Map GovActionId VotingProcedure)} re-encoded in key order ({@code
   * Conway/Governance/Procedures.hs:351-355, :394-405, :500-505} at the pin; relays {@code
   * :332-336, :359-370, :458-463}); the proposals an {@code OSet}: the set tag and the list in
   * transaction order ({@code libs/cardano-data/src/Data/OSet/Strict.hs:112-113}, both trees).
   */
  static Optional<ConwayApplyTxErr> plutusV1V2ContextError(Transaction tx, byte[] rawBody) {
    try {
      ScriptContextBuilder.guardConwayFeaturesForPlutusV1V2(tx);
      return Optional.empty();
    } catch (ScriptContextBuilder.ContextError refused) {
      CborWriter w = new CborWriter().writeArrayHeader(2);
      switch (refused.reason()) {
        case CURRENT_TREASURY_FIELD_NOT_SUPPORTED ->
            w.writeUInt(11).writeUInt(tx.currentTreasuryValue()); // a Word64 coin, raw bits
        case VOTING_PROCEDURES_FIELD_NOT_SUPPORTED -> {
          byte[] votes = bodyField(rawBody, 19);
          if (votes == null) {
            return Optional.empty();
          }
          w.writeUInt(12).writeEncoded(StockCbor.reencode(VOTING_PROCEDURES, votes));
        }
        case PROPOSAL_PROCEDURES_FIELD_NOT_SUPPORTED -> {
          byte[] proposals = bodyField(rawBody, 20);
          if (proposals == null) {
            return Optional.empty();
          }
          w.writeUInt(13).writeEncoded(StockCbor.reencode(PROPOSAL_PROCEDURES, proposals));
        }
        case TREASURY_DONATION_FIELD_NOT_SUPPORTED -> w.writeUInt(14).writeUInt(tx.donation());
        default -> {
          return Optional.empty();
        }
      }
      return Optional.of(new ConwayApplyTxErr.BadTranslation(w.toByteArray()));
    }
  }

  /**
   * Resolve the Conway {@link ConwayApplyTxErr.BadTranslation} for a Phase-2 script-collection
   * {@link ValidationException} raised by {@link Phase2Validator}, inspecting the typed {@link
   * ValidationException#scriptLanguage()} and {@link ValidationException#contextError()} fields
   * before falling back to message inspection.
   */
  static Optional<ConwayApplyTxErr> conwayContextError(
      ValidationException phase2Exception, Transaction tx, byte[] rawBody) {
    if (phase2Exception == null) {
      return Optional.empty();
    }
    WitnessSet.PlutusScript.Language lang = phase2Exception.scriptLanguage().orElse(null);
    ScriptContextBuilder.ContextError ctxErr = phase2Exception.contextError().orElse(null);
    if (lang == WitnessSet.PlutusScript.Language.V1
        || lang == WitnessSet.PlutusScript.Language.V2) {
      Optional<ConwayApplyTxErr> v1v2 = plutusV1V2ContextError(tx, rawBody);
      if (v1v2.isPresent()) {
        return v1v2;
      }
    }
    if (ctxErr != null) {
      return switch (ctxErr.reason()) {
        case BYRON_TX_OUT_IN_CONTEXT -> {
          byte[] src = encodeTxOutSourceCbor(ctxErr);
          yield src == null
              ? Optional.empty()
              : Optional.of(
                  new ConwayApplyTxErr.BadTranslation(
                      new CborWriter()
                          .writeArrayHeader(2)
                          .writeUInt(8)
                          .writeArrayHeader(2)
                          .writeUInt(0)
                          .writeEncoded(src)
                          .toByteArray()));
        }
        case TIME_TRANSLATION_PAST_HORIZON ->
            Optional.of(
                new ConwayApplyTxErr.BadTranslation(
                    new CborWriter()
                        .writeArrayHeader(2)
                        .writeUInt(8)
                        .writeArrayHeader(2)
                        .writeUInt(7)
                        .writeText(ctxErr.detail())
                        .toByteArray()));
        case REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS ->
            Optional.of(
                new ConwayApplyTxErr.BadTranslation(
                    encodeReferenceInputsNotDisjoint(ctxErr.nonDisjointRefInputs())));
        case REDEEMER_POINTER_POINTS_TO_NOTHING -> {
          WitnessSet.Redeemer.Tag tag = ctxErr.redeemerTag().orElse(null);
          yield tag == null || tag.ordinal() > 5
              ? Optional.empty()
              : Optional.of(
                  new ConwayApplyTxErr.BadTranslation(
                      new CborWriter()
                          .writeArrayHeader(2)
                          .writeUInt(8)
                          .writeArrayHeader(2)
                          .writeUInt(2)
                          .writeArrayHeader(2)
                          .writeUInt(tag.ordinal())
                          .writeUInt(Integer.toUnsignedLong(ctxErr.redeemerIndex()))
                          .toByteArray()));
        }
        case CURRENT_TREASURY_FIELD_NOT_SUPPORTED,
            VOTING_PROCEDURES_FIELD_NOT_SUPPORTED,
            PROPOSAL_PROCEDURES_FIELD_NOT_SUPPORTED,
            TREASURY_DONATION_FIELD_NOT_SUPPORTED ->
            lang == null
                    || lang == WitnessSet.PlutusScript.Language.V1
                    || lang == WitnessSet.PlutusScript.Language.V2
                ? plutusV1V2ContextError(tx, rawBody)
                : Optional.empty();
        default -> Optional.empty();
      };
    }
    if (lang != null) {
      // Language was known (and not V1/V2 above, or V1/V2 had no Conway feature error) and no typed
      // ContextError was attached; inspect only the message detail without re-running the V1/V2
      // feature guard.
      return conwayContextErrorFromDetail(phase2Exception.getMessage());
    }
    return conwayContextError(phase2Exception.getMessage(), tx, rawBody);
  }

  /**
   * Resolve the Conway {@link ConwayApplyTxErr.BadTranslation} for a Phase-2 script-collection
   * {@link ValidationException} message raised by {@link Phase2Validator}. Only PlutusV1 and
   * PlutusV2 scripts run {@link ScriptContextBuilder#guardConwayFeaturesForPlutusV1V2}; a PlutusV3
   * or PlutusV4 script failing context translation (such as {@code ByronTxOutInContext}) on a
   * transaction that also carries a Conway-only body field must encode its own context error rather
   * than a V1/V2 feature refusal.
   */
  static Optional<ConwayApplyTxErr> conwayContextError(
      String phase2Message, Transaction tx, byte[] rawBody) {
    boolean isV1OrV2 =
        phase2Message == null
            || phase2Message.contains("for the PlutusV1 script")
            || phase2Message.contains("for the PlutusV2 script");
    if (isV1OrV2) {
      Optional<ConwayApplyTxErr> v1v2 = plutusV1V2ContextError(tx, rawBody);
      if (v1v2.isPresent()) {
        return v1v2;
      }
    }
    return conwayContextErrorFromDetail(phase2Message);
  }

  private static Optional<ConwayApplyTxErr> conwayContextErrorFromDetail(String phase2Message) {
    if (phase2Message == null) {
      return Optional.empty();
    }
    String inner = extractBadTranslationDetail(phase2Message);
    if (inner == null) {
      return Optional.empty();
    }
    if (inner.startsWith("ByronTxOutInContext: ")) {
      byte[] src = encodeTxOutSourceCbor(inner.substring("ByronTxOutInContext: ".length()).trim());
      if (src != null) {
        return Optional.of(
            new ConwayApplyTxErr.BadTranslation(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeEncoded(src)
                    .toByteArray()));
      }
    }
    if (inner.startsWith("TimeTranslationPastHorizon: ")) {
      String detail = inner.substring("TimeTranslationPastHorizon: ".length());
      return Optional.of(
          new ConwayApplyTxErr.BadTranslation(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeUInt(8)
                  .writeArrayHeader(2)
                  .writeUInt(7)
                  .writeText(detail)
                  .toByteArray()));
    }
    if (inner.startsWith("ReferenceInputsNotDisjointFromInputs: ")) {
      String detail = inner.substring("ReferenceInputsNotDisjointFromInputs: ".length()).trim();
      if (!detail.isEmpty()) {
        try {
          List<Transaction.Input> inputs = new ArrayList<>();
          for (String part : detail.split(", ")) {
            int hash = part.lastIndexOf('#');
            byte[] txId = HexFormat.of().parseHex(part.substring(0, hash));
            long ix = Long.parseUnsignedLong(part.substring(hash + 1));
            inputs.add(new Transaction.Input(txId, ix));
          }
          if (!inputs.isEmpty()) {
            return Optional.of(
                new ConwayApplyTxErr.BadTranslation(encodeReferenceInputsNotDisjoint(inputs)));
          }
        } catch (RuntimeException malformed) {
          return Optional.empty();
        }
      }
    }
    return Optional.empty();
  }

  private static String extractBadTranslationDetail(String msg) {
    String prefix = "CollectErrors [BadTranslation (";
    int start = msg.indexOf(prefix);
    if (start < 0) {
      return null;
    }
    int end = msg.lastIndexOf(")] for the Plutus");
    if (end <= start + prefix.length()) {
      return null;
    }
    return msg.substring(start + prefix.length(), end);
  }

  private static byte[] encodeTxOutSourceCbor(ScriptContextBuilder.ContextError ctxErr) {
    if (ctxErr.sourceInput().isPresent()) {
      Transaction.Input in = ctxErr.sourceInput().get();
      return new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeBytes(in.txId())
          .writeUInt(in.index())
          .toByteArray();
    }
    if (ctxErr.sourceOutputIndex().isPresent()) {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(1)
          .writeUInt(ctxErr.sourceOutputIndex().getAsInt())
          .toByteArray();
    }
    return encodeTxOutSourceCbor(ctxErr.detail());
  }

  /**
   * Encode {@code ReferenceInputsNotDisjointFromInputs} (Conway {@code ContextError} tag 15) as
   * {@code [15, [TxIn, ...]]}: a bare list (no 258 tag, upstream {@code NonEmpty} encodes as a
   * list) of the inputs in canonical {@code TxIn} order.
   */
  private static byte[] encodeReferenceInputsNotDisjoint(List<Transaction.Input> inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(15);
    HardForkApplyTxErrCodec.writeTxInList(w, inputs);
    return w.toByteArray();
  }

  /**
   * Read a 258-tagged set of TxIns — definite or indefinite — the inverse of {@link
   * HardForkApplyTxErrCodec#writeTxInList}. Upstream also produces the untagged {@code NonEmpty}
   * list form ({@code Cardano/Ledger/Conway/TxInfo.hs:197, 268-287}), so the set tag is consumed
   * only when one is present — never unconditionally.
   */
  private static List<Transaction.Input> readTxInSet(CborReader r) {
    if (r.peekMajorType() == 6) {
      // AD79: only the set tag 258 is valid here; any other tag is a malformed payload.
      long tag = r.readTag();
      if (tag != 258) {
        throw new CborException("ContextError TxIn set: expected tag 258, got " + tag);
      }
    }
    List<Transaction.Input> inputs = new ArrayList<>();
    HardForkApplyTxErrCodec.readArrayElements(
        r,
        () -> {
          r.readArrayHeader(); // TxIn = [txId, index]
          byte[] txId = CborSegments.bytes(r.readByteString());
          inputs.add(new Transaction.Input(txId, r.readUInt()));
        });
    return inputs;
  }

  /**
   * Read a Conway {@code ContextError} in its wire form. Only tag 15 ({@code
   * ReferenceInputsNotDisjointFromInputs}, {@code [15, nonEmptySet<TxIn>]}) is modelled; any other
   * shape reads as empty.
   */
  static Optional<ScriptContextBuilder.ContextError> readConwayContextError(CborReader r) {
    long len = r.readArrayHeader();
    if (len != 2 || r.readUInt() != 15) {
      return Optional.empty();
    }
    List<Transaction.Input> inputs = readTxInSet(r);
    return inputs.isEmpty()
        ? Optional.empty()
        : Optional.of(
            ScriptContextBuilder.ContextError.referenceInputsNotDisjointFromInputs(inputs));
  }

  private static byte[] encodeTxOutSourceCbor(String detail) {
    if (detail == null) {
      return null;
    }
    try {
      if (detail.startsWith("TxOutFromOutput ")) {
        long ix = Long.parseUnsignedLong(detail.substring("TxOutFromOutput ".length()).trim());
        return new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(ix).toByteArray();
      }
      if (detail.startsWith("TxOutFromInput ")) {
        String ref = detail.substring("TxOutFromInput ".length()).trim();
        int hash = ref.indexOf('#');
        if (hash > 0) {
          byte[] txId = java.util.HexFormat.of().parseHex(ref.substring(0, hash));
          long ix = Long.parseUnsignedLong(ref.substring(hash + 1));
          return new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(0)
              .writeArrayHeader(2)
              .writeBytes(txId)
              .writeUInt(ix)
              .toByteArray();
        }
      }
    } catch (RuntimeException malformed) {
      return null;
    }
    return null;
  }

  /**
   * {@code Voter = [0|1|2|3|4, hash]}: committee key, committee script, DRep key, DRep script, pool
   * ({@code Conway/Governance/Procedures.hs:394-405} at the pin).
   */
  private static final StockCbor.Shape VOTER =
      StockCbor.sum(
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES});

  /**
   * The derived {@code Ord Voter}: {@code CommitteeVoter < DRepVoter < StakePoolVoter}, and within
   * a credential {@code ScriptHashObj < KeyHashObj} ({@code Procedures.hs:351-355}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101}), then the hash. Over the
   * wire tags that is 1, 0, 3, 2, 4.
   */
  private static final Comparator<byte[]> VOTER_ORDER =
      (a, b) -> {
        CborReader ra = new CborReader(MemorySegment.ofArray(a));
        CborReader rb = new CborReader(MemorySegment.ofArray(b));
        ra.readArrayHeader();
        rb.readArrayHeader();
        int byRank = Integer.compare(voterRank(ra.readUInt()), voterRank(rb.readUInt()));
        return byRank != 0
            ? byRank
            : Arrays.compareUnsigned(
                CborSegments.bytes(ra.readByteString()), CborSegments.bytes(rb.readByteString()));
      };

  private static int voterRank(long tag) {
    return switch ((int) tag) {
      case 1 -> 0; // CommitteeVoter (ScriptHashObj)
      case 0 -> 1; // CommitteeVoter (KeyHashObj)
      case 3 -> 2; // DRepVoter (ScriptHashObj)
      case 2 -> 3; // DRepVoter (KeyHashObj)
      default -> 4; // StakePoolVoter
    };
  }

  /** The derived {@code Ord GovActionId}: the transaction id's bytes, then the index. */
  private static final Comparator<byte[]> GOV_ACTION_ID_ORDER =
      (a, b) -> {
        CborReader ra = new CborReader(MemorySegment.ofArray(a));
        CborReader rb = new CborReader(MemorySegment.ofArray(b));
        ra.readArrayHeader();
        rb.readArrayHeader();
        int byTx =
            Arrays.compareUnsigned(
                CborSegments.bytes(ra.readByteString()), CborSegments.bytes(rb.readByteString()));
        return byTx != 0 ? byTx : Long.compareUnsigned(ra.readUInt(), rb.readUInt());
      };

  /**
   * {@code VotingProcedures}: {@code Map Voter (Map GovActionId VotingProcedure)}, each {@code
   * VotingProcedure = [vote, anchor / null]} ({@code Procedures.hs:428-429, :500-505} at the pin).
   */
  private static final StockCbor.Shape VOTING_PROCEDURES =
      StockCbor.map(
          VOTER,
          StockCbor.map(
              StockShapes.GOV_ACTION_ID,
              StockCbor.rec(StockCbor.UINT, StockCbor.nullable(StockShapes.ANCHOR)),
              GOV_ACTION_ID_ORDER),
          VOTER_ORDER);

  /** {@code OSet ProposalProcedure}: tag 258 and the list in transaction order. */
  private static final StockCbor.Shape PROPOSAL_PROCEDURES =
      (in, out) -> {
        if (in.peekMajorType() == 6) {
          long tag = in.readTag();
          if (tag != HardForkApplyTxErrCodec.SET_TAG) {
            throw new com.zw3rk.bean.cbor.CborException("expected set tag 258, found " + tag);
          }
        }
        List<byte[]> items = new ArrayList<>();
        StockCbor.forEachItem(
            in,
            in.readArrayHeader(),
            () -> items.add(StockCbor.one(StockShapes.PROPOSAL_PROCEDURE, in)));
        out.writeTag(HardForkApplyTxErrCodec.SET_TAG);
        StockCbor.writeList(out, items);
      };

  /** The raw value of top-level {@code transaction_body} key {@code key}, or null. */
  private static byte[] bodyField(byte[] rawBody, long key) {
    if (rawBody == null) {
      return null;
    }
    CborReader r = ConwayTx.bodyReader(rawBody);
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long k = r.readUInt();
      if (k == key) {
        return CborSegments.bytes(r.readRawItem());
      }
      r.skipValue();
    }
    return null;
  }
}
