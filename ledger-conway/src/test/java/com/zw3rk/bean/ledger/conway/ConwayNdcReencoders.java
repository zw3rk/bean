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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.*;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.ledger.conway.ConwayTx.DecodedTransaction;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * An overlay for the NDC {@code cbor-decoding} report (NDC #15): turns the seven decode-only rules
 * of {@link ConwayCborDatasetMappings} that have valid samples ({@code certificate}, {@code
 * datum_option}, {@code drep}, {@code redeemer}, {@code script}, {@code transaction_input}, {@code
 * voting_procedure}) into {@link RuleMapping.State#ROUND_TRIP} rules whose re-encoding is {@link
 * NdcTypedReencoders} applied to the typed object bean's production wire decoder built. {@code
 * block}, {@code header_body} and {@code transaction} stay decode-only: the corpus has no valid
 * sample for them, so nothing could be re-encoded.
 *
 * <p>The verdict is not re-implemented. Every overlaid codec first runs the original mapping's
 * codec on the same input (the single-item pre-check, the wire decoder and its framing gate), so
 * ACCEPT and REJECT are exactly those of {@link ConwayCborDatasetMappings}. Only then does it
 * decode the same wrapped transaction a second time to reach the typed object (the original codec
 * discards it) and encode that object. The wrapper of each rule is the original's, repeated here
 * ({@code NdcTypedReencodersTest} checks that the typed object reaches the encoder for each).
 *
 * <p>The dataset ratchet ({@code ConwayCborDatasetTest}) keeps running the original mappings and is
 * unaffected: only the NDC report test applies this overlay.
 */
final class ConwayNdcReencoders {

  private ConwayNdcReencoders() {}

  /** The rules this overlay re-encodes, by rule name. */
  static final List<String> REENCODED =
      List.of(
          "certificate",
          "datum_option",
          "drep",
          "redeemer",
          "script",
          "transaction_input",
          "voting_procedure");

  /** What each re-encoder is, for the report: the upstream basis of the rule. */
  private static final Map<String, String> BASIS =
      Map.of(
          "certificate",
          "typed Cert, serialised field by field (Conway/TxCert.hs:490-536,:646-665, not"
              + " memoised); refused (a non-pass) where bean's typed Cert cannot carry the bytes:"
              + " pool registration, and tags 15 (resign_committee_cold) and 18 (update_drep),"
              + " whose typed Cert records drop the anchor, so those samples are not re-encoded",
          "datum_option",
          "typed OutputDatum: [0,hash] or [1,#6.24(inline)]; the inline BinaryData bytes are bean's"
              + " retained slice (memoised upstream, Plutus/Data.hs:217-218)",
          "drep",
          "typed Cert.DRep, serialised field by field (DRep.hs:74-88, not memoised)",
          "redeemer",
          "typed Redeemer: record built from fields; plutus_data is bean's retained item (Data is"
              + " memoised upstream, Plutus/Data.hs:111-116)",
          "script",
          "typed reference script: [type, plutus bytes], or [0, native] from the typed NativeScript"
              + " tree (Alonzo/Scripts.hs:718-726, not memoised)",
          "transaction_input",
          "typed Transaction.Input, serialised field by field (TxIn.hs:120-124, not memoised)",
          "voting_procedure",
          "typed Vote and Anchor, serialised field by field (Procedures.hs:500-505, not memoised)");

  /**
   * {@code base} with the seven rules replaced; every other mapping is returned unchanged and in
   * order.
   */
  static List<RuleMapping> overlay(List<RuleMapping> base, int pv) {
    Map<String, Function<RuleMapping, RuleMapping>> by =
        Map.of(
            "certificate", m -> certificate(m, pv),
            "datum_option", m -> datumOption(m, pv),
            "drep", m -> drep(m, pv),
            "redeemer", m -> redeemer(m, pv),
            "script", m -> script(m, pv),
            "transaction_input", m -> transactionInput(m, pv),
            "voting_procedure", m -> votingProcedure(m, pv));
    List<RuleMapping> out = new ArrayList<>(base.size());
    for (RuleMapping m : base) {
      Function<RuleMapping, RuleMapping> f = by.get(m.rule());
      if (f == null) {
        out.add(m);
        continue;
      }
      if (m.state() != RuleMapping.State.DECODE_ONLY) {
        throw new IllegalStateException(
            m.rule() + ": the overlay expects a decode-only base mapping, found " + m.state());
      }
      out.add(f.apply(m));
    }
    return out;
  }

  // ---- the seven rules ----------------------------------------------------------------------

  private static RuleMapping certificate(RuleMapping base, int pv) {
    return reencoded(
        base,
        in -> bodyWith(4, list1(in)),
        pv,
        t -> {
          List<Cert> certs = t.body().certificates().certs();
          return NdcTypedReencoders.certificate(only(certs, "certificate"));
        });
  }

  private static RuleMapping datumOption(RuleMapping base, int pv) {
    return reencoded(
        base,
        in -> bodyWithOutput(cat(hex("a30040010002"), in)),
        pv,
        t -> NdcTypedReencoders.datumOption(only(t.body().outputs(), "output").datum()));
  }

  private static RuleMapping drep(RuleMapping base, int pv) {
    return reencoded(
        base,
        in -> bodyWith(4, list1(cat(hex("830982"), hex("00581c"), zeros(28), in))),
        pv,
        t -> {
          Cert cert = only(t.body().certificates().certs(), "certificate");
          if (cert instanceof Cert.DelegStaking d
              && d.delegatee() instanceof Cert.Delegatee.Vote v) {
            return NdcTypedReencoders.drep(v.drep());
          }
          throw new IllegalStateException("the wrapper certificate is not a vote delegation");
        });
  }

  private static RuleMapping redeemer(RuleMapping base, int pv) {
    return reencodedWitnessSet(
        base,
        in -> cat(hex("a10581"), in),
        pv,
        t -> NdcTypedReencoders.redeemer(only(t.witnessSet().redeemers(), "redeemer")));
  }

  private static RuleMapping script(RuleMapping base, int pv) {
    return reencoded(
        base,
        in -> bodyWithOutput(cat(hex("a30040010003"), cborInCbor(in))),
        pv,
        t -> NdcTypedReencoders.script(only(t.body().outputs(), "output")));
  }

  private static RuleMapping transactionInput(RuleMapping base, int pv) {
    return reencoded(
        base,
        ConwayCborDatasetWrappers::bodyWithInput,
        pv,
        t -> NdcTypedReencoders.transactionInput(only(t.body().inputs(), "input")));
  }

  private static RuleMapping votingProcedure(RuleMapping base, int pv) {
    return reencoded(
        base,
        in -> bodyWith(19, cat(hex("a1"), keyCredential(), hex("a1"), govActionId(), in)),
        pv,
        t -> {
          Governance.TxGovernance gov = t.body().governance();
          Governance.Voter voter = onlyKey(gov.votes(), "voter");
          Map<Governance.GovActionId, Governance.Vote> votes = gov.votes().get(voter);
          Governance.GovActionId action = onlyKey(votes, "action");
          Cert.Anchor anchor =
              gov.voteAnchors().getOrDefault(voter, Map.of()).get(action); // null when nil
          return NdcTypedReencoders.votingProcedure(votes.get(action), anchor);
        });
  }

  // ---- plumbing -----------------------------------------------------------------------------

  /**
   * A body-embedded rule: the wrapper puts the sample in a body, the encoder reads the typed tx.
   */
  private static RuleMapping reencoded(
      RuleMapping base,
      UnaryOperator<byte[]> wrapBody,
      int pv,
      Function<DecodedTransaction, byte[]> encode) {
    return roundTrip(
        base,
        input -> {
          base.codec().run(input); // the original verdict and framing gates, unchanged
          DecodedTransaction t = ConwayTx.decodeTransaction(txWithBody(wrapBody.apply(input)), pv);
          return encoded(() -> encode.apply(t));
        });
  }

  /** As {@link #reencoded}, for a rule whose sample sits in the witness set. */
  private static RuleMapping reencodedWitnessSet(
      RuleMapping base,
      UnaryOperator<byte[]> wrapWitnessSet,
      int pv,
      Function<DecodedTransaction, byte[]> encode) {
    return roundTrip(
        base,
        input -> {
          base.codec().run(input);
          DecodedTransaction t =
              ConwayTx.decodeTransaction(tx(MIN_BODY, wrapWitnessSet.apply(input), hex("f6")), pv);
          return encoded(() -> encode.apply(t));
        });
  }

  /**
   * The ROUND_TRIP mapping that replaces {@code base}: same rule, same production entry point, the
   * same declared rejections; {@code reason} carries the upstream basis for the report.
   */
  private static RuleMapping roundTrip(RuleMapping base, RuleMapping.Codec codec) {
    return new RuleMapping(
        base.rule(),
        RuleMapping.State.ROUND_TRIP,
        base.entryPoint() + "; re-encoder ConwayNdcReencoders.java / NdcTypedReencoders.java",
        BASIS.get(base.rule()),
        base.rejections(),
        codec);
  }

  /**
   * The re-encoding step. The verdict belongs to the wire decoder that ran before it: when the
   * encoder itself refuses a typed object the decoder accepted, it returns no bytes (the harness
   * reports {@code REENCODE_UNNORMALISABLE} on a valid sample) and does not throw, as a throw would
   * count as a REJECT and hide that the decoder accepted the sample.
   *
   * <p>The refusal message ({@code refused.getMessage()}, for example that the typed {@code
   * UpdateDRep} drops the anchor) cannot travel through the harness, which sees only the empty
   * bytes. It is not lost: {@link NdcTypedReencoders} words each refusal, {@code BASIS} repeats the
   * cause per rule, and {@code CborPragmaReport} writes that basis into {@code failures[].reason}
   * of a refused sample (an empty re-encoding), instead of the normaliser's "truncated item".
   */
  private static byte[] encoded(Supplier<byte[]> encoder) {
    try {
      return encoder.get();
    } catch (CborException | IllegalStateException | IllegalArgumentException refused) {
      return new byte[0];
    }
  }

  /** A governance action id {@code [h32, 0]}, the original voting wrapper's. */
  private static byte[] govActionId() {
    return cat(hex("825820"), zeros(32), hex("00"));
  }

  private static <T> T only(List<T> items, String what) {
    if (items.size() != 1) {
      throw new IllegalStateException("expected one " + what + ", found " + items.size());
    }
    return items.get(0);
  }

  private static <K> K onlyKey(Map<K, ?> map, String what) {
    if (map.size() != 1) {
      throw new IllegalStateException("expected one " + what + ", found " + map.size());
    }
    return map.keySet().iterator().next();
  }
}
