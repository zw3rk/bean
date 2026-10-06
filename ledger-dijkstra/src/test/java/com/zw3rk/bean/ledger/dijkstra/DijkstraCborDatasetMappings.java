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
package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.*;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.EnactedParamUpdate;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MaryValueEncoder;
import com.zw3rk.bean.ledger.conway.PParamGroups;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * The Dijkstra rules of the CBOR dataset and how each is run against bean (CBD rules 6 and 7): one
 * explicit entry per rule of the corpus, in the dataset's own order.
 *
 * <p><b>Rejection types.</b> bean's Dijkstra decoders signal malformed bytes with {@link
 * IllegalStateException} (a failed grammar check, e.g. {@code DijkstraCredentials.java:63}), {@link
 * IllegalArgumentException} (a value-type invariant, e.g. the 28-byte hash of {@code Credential})
 * and {@link CborException} (the reader; {@code TxEnvelope.Malformed} and {@code
 * TxPartGrammar.Refused} are subclasses). Anything else a decoder throws is a CRASH.
 *
 * <p><b>The transaction path.</b> The rules below the transaction (certificate, output, witness,
 * governance, the Dijkstra body keys ...) are decoded inside a transaction, and so a sample is
 * embedded in the smallest transaction that reaches its decoder ({@link DijkstraDatasetWrappers})
 * and run through {@link DijkstraTx#decodeTransaction(byte[])}, the entry point that decodes a
 * Dijkstra transaction from the wire: it applies the production framing gate ({@code
 * TxEnvelope.read} at decoder version 12), the level-aware Dijkstra body decoder, the reused Conway
 * body and witness-set decoders, and the Dijkstra witness-set novelties. {@link #decodeAll} then
 * forces the typed views the Dijkstra-owned body keys (14, 23, 24, 25, 26, 27) only preserve raw at
 * decode time, since the validator reads them lazily and a malformed one is a rejection of the
 * transaction. The block path decodes a transaction body with the Conway body decoder instead
 * ({@code ConwayBlockBody.java:241}, {@code pairAtMajor}) and contains a refusal to the one
 * transaction; it is the entry point of the {@code block_body} and {@code block} rules only.
 *
 * <p><b>Prototype generation.</b> The Dijkstra decoders read the armed Leios prototype generation,
 * {@code LeiosPrototype.active()}, which is {@code W35} unless configured. The dataset was
 * generated at ledger {@code 6176e413}, bean's pins are {@code a8202cd7f3} and {@code d93c6546};
 * the CDDL at the three revisions is compared in {@code conformance/cbor-dataset/ README.md}.
 *
 * <p><b>Whole input.</b> The dataset's sample is one complete CBOR item; {@link
 * DijkstraDatasetWrappers#oneItem} rejects a sample with bytes after the item before it is
 * embedded.
 */
final class DijkstraCborDatasetMappings {

  private DijkstraCborDatasetMappings() {}

  @SuppressWarnings("unchecked")
  private static final Class<? extends Throwable>[] REJECTS =
      new Class[] {
        IllegalStateException.class, IllegalArgumentException.class, CborException.class
      };

  /**
   * The Leios prototype generation every Dijkstra decode runs under, passed explicitly to each
   * entry point that takes one. W36 is the generation of bean's Leios pin ({@code d93c6546} keeps
   * the W36 shapes: {@code block_transaction}, {@code reward_account} intervals) and the only one
   * that admits top-level body keys 24 and 27, which the dataset's top-level bodies carry. The
   * armed default, W35, is the older magic-164 generation.
   */
  static final LeiosPrototype PROTOTYPE = LeiosPrototype.W36;

  private static final String TX_ENTRY =
      "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:156"
          + " (decodeTransaction, via TxEnvelope.read at cbor/.../TxEnvelope.java:167)";

  private static final String NO_ENCODER =
      "bean keeps this value only as the verbatim bytes of its enclosing transaction part and has"
          + " no encoder for the decoded type";

  /** One mapping per corpus rule. */
  static List<RuleMapping> rules(EraContext ctx) {
    int pv = ctx.protocolMajor();
    List<RuleMapping> m = new ArrayList<>();
    m.add(accountBalanceInterval());
    m.add(accountBalanceIntervals());
    m.add(auxiliaryData());
    m.add(block());
    m.add(blockBody(pv));
    m.add(certificate());
    m.add(certificates());
    m.add(costModels());
    m.add(credential());
    m.add(datumOption());
    m.add(drep());
    m.add(govAction());
    m.add(header());
    m.add(headerBody());
    m.add(nativeScript());
    m.add(plutusData());
    m.add(proposalProcedure());
    m.add(proposalProcedures());
    m.add(protocolParamUpdate());
    m.add(redeemers());
    m.add(relay());
    m.add(script());
    m.add(subTransactionBody());
    m.add(transaction());
    m.add(transactionBody());
    m.add(transactionInput());
    m.add(transactionOutput());
    m.add(transactionWitnessSet());
    m.add(value());
    m.add(votingProcedure());
    m.add(votingProcedures());
    return m;
  }

  // ---- the transaction path ------------------------------------------------------------------

  /**
   * Decode a transaction as the wire does, then force the lazily typed views of the Dijkstra body
   * keys (a malformed one rejects the transaction when the validator reads it).
   */
  static DijkstraTx.DecodedTransaction decodeAll(byte[] tx) {
    DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(tx, PROTOTYPE);
    force(d.body());
    return d;
  }

  private static void force(DijkstraTransaction t) {
    t.guardsDecoded();
    t.requiredTopLevelGuardsDecoded();
    t.directDepositsDecoded();
    t.accountBalanceIntervalsDecoded();
    t.startingAccountBalanceIntervalsDecoded();
    t.subTransactionsDecoded().ifPresent(subs -> subs.forEach(s -> force(s.body())));
  }

  /**
   * One rule decoded inside a transaction. {@code reencode} turns the decoded transaction into the
   * re-encoding bean owns for the rule; {@code null} reencode with a {@code reason} is DECODE_ONLY.
   */
  private static RuleMapping viaTx(
      String rule,
      String entry,
      String reason,
      UnaryOperator<byte[]> wrap,
      Function<DijkstraTx.DecodedTransaction, byte[]> reencode) {
    RuleMapping.Codec codec =
        input -> {
          DijkstraTx.DecodedTransaction d = decodeAll(wrap.apply(oneItem(input)));
          return reencode == null ? null : reencode.apply(d);
        };
    return reason == null
        ? RuleMapping.roundTrip(rule, entry, codec, REJECTS)
        : RuleMapping.decodeOnly(rule, entry, reason, codec, REJECTS);
  }

  private static RuleMapping decodeOnlyViaTx(
      String rule, String entry, String reason, UnaryOperator<byte[]> wrap) {
    return viaTx(rule, entry, reason, wrap, d -> null);
  }

  // ---- the Dijkstra body keys ----------------------------------------------------------------

  /**
   * {@code account_balance_interval}: DECODE_ONLY. Embedded as the interval of a one-entry {@code
   * account_balance_intervals} (body key 26, keyed by a reward account, the shape W36 admits) of a
   * transaction body. The decoder is {@code AccountBalanceIntervals.decodeInterval}; bean keeps the
   * key as raw CBOR and has no encoder for the decoded interval.
   */
  private static RuleMapping accountBalanceInterval() {
    return decodeOnlyViaTx(
        "account_balance_interval",
        "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/AccountBalanceIntervals.java:205"
            + " (decode, interval arm :269) reached from DijkstraTransaction.java:172",
        NO_ENCODER + " (AccountBalanceIntervals has no encoder)",
        in -> txWithBody(bodyWith(26, map(bstr(H29), in))));
  }

  /** {@code account_balance_intervals}: DECODE_ONLY, body key 26. */
  private static RuleMapping accountBalanceIntervals() {
    return decodeOnlyViaTx(
        "account_balance_intervals",
        "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/AccountBalanceIntervals.java:205"
            + " (decode) reached from DijkstraTransaction.java:172",
        NO_ENCODER + " (AccountBalanceIntervals has no encoder)",
        in -> txWithBody(bodyWith(26, in)));
  }

  /**
   * {@code sub_transaction_body}: DECODE_ONLY. A sub-transaction exists only inside the top-level
   * body's key 23, so the sample is the body of the one sub-transaction {@code [sample, {}, nil]}
   * of {@code sub_transactions}; {@code SubTransaction.decodeOrderedSet} decodes it level-aware
   * (forced by {@link #decodeAll}). bean keeps the sub-body's verbatim bytes (its id is their hash)
   * but has no encoder.
   */
  private static RuleMapping subTransactionBody() {
    return decodeOnlyViaTx(
        "sub_transaction_body",
        "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/SubTransaction.java:91"
            + " (decodeOrderedSet -> decodeOne :133 -> DijkstraTx.decodeBody :344 level-aware)",
        NO_ENCODER + " (SubTransaction retains rawBody, never re-encodes the typed body)",
        in -> txWithBody(bodyWith(23, arr(arr(in, EMPTY_MAP, NIL)))));
  }

  // ---- transaction parts ---------------------------------------------------------------------

  /**
   * {@code transaction}: ROUND_TRIP through production's envelope writer, {@code
   * TxEnvelope.dijkstra} ({@code cbor/.../TxEnvelope.java:253}), the encoder a relay re-serves a
   * transaction with, over the three verbatim parts the decoder retained.
   */
  private static RuleMapping transaction() {
    return RuleMapping.roundTrip(
        "transaction",
        TX_ENTRY,
        input -> {
          DijkstraTx.DecodedTransaction d = decodeAll(oneItem(input));
          return TxEnvelope.dijkstra(d.rawBody(), d.rawWitnessSet(), d.rawAuxiliaryData());
        },
        REJECTS);
  }

  /** {@code transaction_body}: hashed, so ROUND_TRIP over the verbatim body bytes bean keeps. */
  private static RuleMapping transactionBody() {
    return viaTx(
        "transaction_body",
        TX_ENTRY + ", body " + "DijkstraTx.java:344 (decodeBody)",
        null,
        in -> txWithBody(in),
        DijkstraTx.DecodedTransaction::rawBody);
  }

  /** {@code transaction_witness_set}: hashed, ROUND_TRIP over the verbatim witness-set bytes. */
  private static RuleMapping transactionWitnessSet() {
    return viaTx(
        "transaction_witness_set",
        TX_ENTRY + ", witness set typed at DijkstraTx.java:224 (typeWitnessSet)",
        null,
        in -> txWithWitnessSet(in),
        DijkstraTx.DecodedTransaction::rawWitnessSet);
  }

  /**
   * {@code auxiliary_data}: hashed, ROUND_TRIP over the verbatim bytes of the aux slot. A bare
   * {@code nil} is the slot's own absent form, not an {@code auxiliary_data}, so it is rejected.
   */
  private static RuleMapping auxiliaryData() {
    return viaTx(
        "auxiliary_data",
        TX_ENTRY + ", aux slot read at decoder version 12 (DijkstraTx.java:190)",
        null,
        in -> txWithAuxiliaryData(in),
        d -> {
          if (d.rawAuxiliaryData() == null) {
            throw new IllegalStateException("nil is the absent slot, not an auxiliary_data");
          }
          return d.rawAuxiliaryData();
        });
  }

  /** {@code transaction_input}: DECODE_ONLY, the one input of the body's key 0. */
  private static RuleMapping transactionInput() {
    return decodeOnlyViaTx(
        "transaction_input",
        TX_ENTRY + ", ConwayTx.decodeInputs (ledger-conway ConwayTx.java:1677)",
        NO_ENCODER + " (the typed Transaction.Input has no encoder; the body keeps its bytes)",
        in -> txWithBody(bodyWithInput(in)));
  }

  /** {@code transaction_output}: DECODE_ONLY, the one output of the body's key 1. */
  private static RuleMapping transactionOutput() {
    return decodeOnlyViaTx(
        "transaction_output",
        TX_ENTRY + ", ConwayTx.decodeOutputs (ledger-conway ConwayTx.java:1719)",
        NO_ENCODER + " (the typed Transaction.Output has no encoder; the body keeps its bytes)",
        in -> txWithBody(bodyWithOutput(in)));
  }

  /**
   * {@code value}: ROUND_TRIP, the value of the one output {@code [address, sample]}, re-encoded by
   * {@code MaryValueEncoder} (bean's byte-identical encoder of the reference's {@code EncCBOR
   * MaryValue}).
   */
  private static RuleMapping value() {
    return viaTx(
        "value",
        TX_ENTRY + ", ConwayOutputCodec.decodeSizedOutput value arm (ledger-conway :346)",
        null,
        in -> txWithBody(bodyWithOutput(arr(bstr(H29), in))),
        d -> {
          List<Transaction.Output> outs = d.body().outputs();
          if (outs.size() != 1) {
            throw new IllegalStateException("expected one output, got " + outs.size());
          }
          return MaryValueEncoder.encode(outs.get(0).value());
        });
  }

  /** {@code datum_option}: DECODE_ONLY, the datum of a babbage-form output ({@code 2: sample}). */
  private static RuleMapping datumOption() {
    return decodeOnlyViaTx(
        "datum_option",
        TX_ENTRY
            + ", ConwayOutputCodec.decodeDatumOption (ledger-conway ConwayOutputCodec.java:150)",
        NO_ENCODER + " (the typed OutputDatum has no encoder)",
        in -> txWithBody(bodyWithOutput(outputWith(2, in))));
  }

  /** {@code script}: DECODE_ONLY, the reference script of a babbage-form output ({@code 3}). */
  private static RuleMapping script() {
    return decodeOnlyViaTx(
        "script",
        TX_ENTRY + ", script_ref arm (ledger-conway ConwayOutputCodec.java:196)",
        NO_ENCODER + " (a reference script is kept as raw bytes and hashed)",
        in -> txWithBody(bodyWithOutput(outputWith(3, cborInCbor(in)))));
  }

  // ---- witness-set items ---------------------------------------------------------------------

  /**
   * {@code native_script}: DECODE_ONLY, element of the witness set's key 1. A {@code
   * script_require_guard} arm (tag 6) is a Dijkstra novelty the reused Conway decoder refuses and
   * {@code DijkstraWitnessSet.recognise} defers, so there is no typed script to take the stored
   * bytes from.
   */
  private static RuleMapping nativeScript() {
    return decodeOnlyViaTx(
        "native_script",
        TX_ENTRY + ", witness set key 1 (ConwayTx.java:1759, NativeScriptDecoder.java:72)",
        "a script_require_guard arm (tag 6) is deferred as a Dijkstra novelty"
            + " (DijkstraWitnessSet.recognise), leaving no typed NativeScriptWitness.rawScript to"
            + " take the hashed bytes from; "
            + NO_ENCODER,
        in -> txWithWitnessSet(map(uint(1), arr(in))));
  }

  /**
   * {@code plutus_data}: ROUND_TRIP, hashed. bean keeps the datum's verbatim bytes ({@code
   * WitnessSet.plutusDatums}, {@code ConwayTx.java:1782}) and hashes those, so they are what is
   * compared.
   */
  private static RuleMapping plutusData() {
    return RuleMapping.roundTrip(
        "plutus_data",
        TX_ENTRY + ", witness set key 4 (ledger-conway ConwayTx.java:1782)",
        input -> {
          DijkstraTx.DecodedTransaction d =
              decodeAll(txWithWitnessSet(map(uint(4), arr(oneItem(input)))));
          var ws = d.witnessSet();
          if (ws.isEmpty() || ws.get().plutusDatums().size() != 1) {
            throw new IllegalStateException("the datum was not typed");
          }
          return ws.get().plutusDatums().get(0);
        },
        REJECTS);
  }

  /**
   * {@code redeemers}: DECODE_ONLY, witness-set key 5 (a map, as protocol version 12 requires).
   * bean retains each redeemer's own bytes, not the container's.
   */
  private static RuleMapping redeemers() {
    return decodeOnlyViaTx(
        "redeemers",
        TX_ENTRY + ", witness set key 5 (ConwayTx.decodeRedeemers, ledger-conway :1919)",
        "bean retains each redeemer's own bytes (WitnessSet.Redeemer.redeemerCbor), not the"
            + " container's; the guarding tag 6 is a Dijkstra novelty deferred by"
            + " DijkstraWitnessSet.recognise",
        in -> txWithWitnessSet(map(uint(5), in)));
  }

  // ---- certificates, governance --------------------------------------------------------------

  /** {@code certificates}: DECODE_ONLY, body key 4. */
  private static RuleMapping certificates() {
    return decodeOnlyViaTx(
        "certificates",
        TX_ENTRY
            + ", ConwayTx.decodeCertificates (ledger-conway ConwayTx.java:822) after"
            + " DijkstraTx.requireNoRemovedCertificateTags",
        NO_ENCODER + " (Certificates is a decoded summary)",
        in -> txWithBody(bodyWith(4, in)));
  }

  /** {@code certificate}: DECODE_ONLY, the one certificate of body key 4. */
  private static RuleMapping certificate() {
    return decodeOnlyViaTx(
        "certificate",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway ConwayTx.java:822)",
        NO_ENCODER + " (Certificates is a decoded summary)",
        in -> txWithBody(bodyWith(4, arr(in))));
  }

  /** {@code drep}: DECODE_ONLY, the drep of a vote-delegation certificate (tag 9). */
  private static RuleMapping drep() {
    return decodeOnlyViaTx(
        "drep",
        TX_ENTRY + ", ConwayTx.readDRep (ledger-conway ConwayTx.java:1192) in decodeCertificates",
        NO_ENCODER + " (Cert.DRep has no encoder)",
        in -> txWithBody(bodyWith(4, arr(arr(uint(9), keyHashCredential(), in)))));
  }

  /** {@code relay}: DECODE_ONLY, the relay of a pool registration certificate (tag 3). */
  private static RuleMapping relay() {
    return decodeOnlyViaTx(
        "relay",
        TX_ENTRY
            + ", ConwayTx.decodeRelay (ledger-conway ConwayTx.java:1236) in decodeCertificates",
        NO_ENCODER + " (the pool registration keeps a decoded summary of its relays)",
        in -> txWithBody(bodyWith(4, arr(poolRegistrationWithRelay(in)))));
  }

  /**
   * Governance rules: the transaction path, then {@code Governance.fromTxBody} on the retained body
   * bytes, the decoder that types the tabled proposals and the cast votes.
   */
  private static RuleMapping governance(
      String rule, String entry, String reason, UnaryOperator<byte[]> wrap) {
    return viaTx(
        rule,
        entry,
        reason,
        wrap,
        d -> {
          Governance.fromTxBody(d.rawBody());
          return null;
        });
  }

  private static final String GOV_ENTRY =
      TX_ENTRY
          + ", then Governance.fromTxBody (ledger-conway Governance.java:317) on the retained body";

  /** {@code voting_procedures}: DECODE_ONLY, body key 19. */
  private static RuleMapping votingProcedures() {
    return governance(
        "voting_procedures",
        GOV_ENTRY + " -> decodeVotingProceduresWithAnchors (:441)",
        NO_ENCODER + " (Governance.VotingProcedures is a decoded summary)",
        in -> txWithBody(bodyWith(19, in)));
  }

  /** {@code voting_procedure}: DECODE_ONLY, the one vote of a one-voter body key 19. */
  private static RuleMapping votingProcedure() {
    return governance(
        "voting_procedure",
        GOV_ENTRY + " -> decodeVotingProceduresWithAnchors (:441)",
        NO_ENCODER + " (Governance.VotingProcedures is a decoded summary)",
        in ->
            txWithBody(
                bodyWith(19, map(arr(uint(0), bstr(H28)), map(arr(bstr(H32), uint(0)), in)))));
  }

  /** {@code proposal_procedures}: DECODE_ONLY, body key 20. */
  private static RuleMapping proposalProcedures() {
    return governance(
        "proposal_procedures",
        GOV_ENTRY + " -> decodeProposalProcedures (:345)",
        NO_ENCODER + " (Governance.ProposalProcedure is a decoded summary)",
        in -> txWithBody(bodyWith(20, in)));
  }

  /** {@code proposal_procedure}: DECODE_ONLY, the one proposal of body key 20. */
  private static RuleMapping proposalProcedure() {
    return governance(
        "proposal_procedure",
        GOV_ENTRY + " -> decodeProposalProcedure (:417)",
        NO_ENCODER + " (Governance.ProposalProcedure is a decoded summary)",
        in -> txWithBody(bodyWith(20, arr(in))));
  }

  /** {@code gov_action}: DECODE_ONLY, the action of the one proposal of body key 20. */
  private static RuleMapping govAction() {
    return governance(
        "gov_action",
        GOV_ENTRY + " -> decodeGovAction (:470)",
        NO_ENCODER + " (Governance.GovAction is a decoded summary)",
        in -> txWithBody(bodyWith(20, arr(DijkstraDatasetWrappers.proposalProcedure(in)))));
  }

  /**
   * {@code protocol_param_update}: DECODE_ONLY, the update of a parameter-change action. bean keeps
   * the update as raw bytes ({@code Governance.java:481}) and reads only what it needs from them
   * when an action is ratified: {@code EnactedParamUpdate.decode} (the reward-formula fields) and
   * {@code PParamGroups.modifiedGroups} (the DRep and security group of each key), each skipping
   * the values it does not read. Neither is a validating decoder of the map, which is the finding.
   */
  private static RuleMapping protocolParamUpdate() {
    return viaTx(
        "protocol_param_update",
        GOV_ENTRY
            + " -> decodeGovAction (:481, the update stays raw), then the ratification readers"
            + " ledger-conway EnactedParamUpdate.java:77 and PParamGroups.java:135",
        "bean has no validating decoder of the update map: it keeps the bytes and reads only the"
            + " reward-formula fields and the key groups at ratification; "
            + NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(20, arr(DijkstraDatasetWrappers.proposalProcedure(parameterChange(in))))),
        d -> {
          var proposals = Governance.fromTxBody(d.rawBody()).proposals();
          for (var p : proposals) {
            if (p.action() instanceof Governance.GovAction.ParameterChange pc) {
              EnactedParamUpdate.decode(pc.protocolParamUpdate());
              PParamGroups.modifiedGroups(pc.protocolParamUpdate());
            }
          }
          return null;
        });
  }

  /**
   * {@code cost_models}: ROUND_TRIP through {@code CostModels.decode} and {@code encodeCbor}. This
   * is bean's one typed decoder of the rule; a transaction carries cost models only inside a
   * parameter-change update, which bean keeps raw, so the wire path never calls it. The sample is
   * read at the cursor of a reader and must consume the whole input.
   */
  private static RuleMapping costModels() {
    return RuleMapping.roundTrip(
        "cost_models",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CostModels.java:82"
            + " (decode, encodeCbor :148); reached by SnapshotLoader.java:271 and node-app"
            + " PreConwayPParamUpdate.java:187, never by a transaction (the update stays raw)",
        input -> {
          CborReader r = new CborReader(MemorySegment.ofArray(input));
          CostModels decoded = CostModels.decode(r);
          if (r.hasRemaining()) {
            throw new IllegalStateException("bytes after the cost_models item");
          }
          return decoded.encodeCbor();
        },
        REJECTS);
  }

  /**
   * {@code credential}: DECODE_ONLY, the one decoder the three Dijkstra credential-keyed body
   * fields share. ledger-dijkstra and ledger-conway have no credential encoder; the only ones are
   * node-app's {@code StakingQueryCodec.writeCredential} and {@code
   * PulserFreezeSidecarCodec.writeCred}, which a ledger-dijkstra test cannot reach, and an encoder
   * written inside this mapping would measure test code (CBD rule 6). So the decode verdict is the
   * whole check.
   */
  private static RuleMapping credential() {
    return RuleMapping.decodeOnly(
        "credential",
        "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraCredentials.java:59"
            + " (decode)",
        "neither ledger-dijkstra nor ledger-conway has a credential encoder (the only ones are in"
            + " node-app: StakingQueryCodec.writeCredential, PulserFreezeSidecarCodec.writeCred,"
            + " unreachable from this module)",
        input -> {
          CborReader r = new CborReader(MemorySegment.ofArray(input));
          DijkstraCredentials.decode(r);
          if (r.hasRemaining()) {
            throw new IllegalStateException("bytes after the credential item");
          }
          return null;
        },
        REJECTS);
  }

  // ---- blocks --------------------------------------------------------------------------------

  /**
   * A contained refusal is a rejection: the block-body decoder keeps a transaction it cannot decode
   * as an entry with {@code decoded() == false} instead of throwing ({@code
   * ConwayBlockBody.java:271}, {@code undecodable}); the node cannot apply it, so a sample whose
   * transaction is contained is not decoded.
   */
  private static ConwayBlockBody requireDecoded(ConwayBlockBody body) {
    for (int i = 0; i < body.transactions().size(); i++) {
      var tx = body.transactions().get(i);
      if (!tx.decoded()) {
        throw new IllegalStateException(
            "transaction " + i + " was contained as undecodable: " + tx.decodeFailure());
      }
    }
    return body;
  }

  /**
   * {@code block_body}: DECODE_ONLY, the CIP-176 non-segregated body of a Dijkstra block through
   * {@code ConwayBlockBody.decodeNonSegregated} at the report's protocol major, the entry the
   * follower uses ({@code ConwayShapedBody.of}). bean has no block-body encoder.
   */
  private static RuleMapping blockBody(int protocolMajor) {
    return RuleMapping.decodeOnly(
        "block_body",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:448"
            + " (decodeNonSegregated), as consensus ConwayShapedBody.java:69",
        "bean has no block_body encoder (a forged body is built by DijkstraNonSegregatedBody)",
        input -> {
          requireDecoded(ConwayBlockBody.decodeNonSegregated(oneItem(input), protocolMajor));
          return null;
        },
        REJECTS);
  }

  /**
   * {@code block}: DECODE_ONLY, reject-only in the dataset. The sample is wrapped as the Dijkstra
   * arm of a {@code cardanoBlock} ({@code [8, block]}) and decoded as a fetched block is: {@code
   * BlockView.decode} (header, body segments) then {@code ConwayShapedBody.of} (the transactions).
   */
  private static RuleMapping block() {
    return RuleMapping.decodeOnly(
        "block",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockView.java:195"
            + " (decode), then"
            + " consensus/src/main/java/com/zw3rk/bean/consensus/runtime/ConwayShapedBody.java:66"
            + " (of)",
        "bean has no block encoder on this path and the dataset has no valid block sample",
        input -> {
          byte[] bare =
              concat(new byte[] {(byte) 0x82}, uint(BlockView.DIJKSTRA_BLOCK), oneItem(input));
          BlockView view = BlockView.decode(bare);
          view.requireParsed();
          requireDecoded(ConwayShapedBody.of(view));
          return null;
        },
        REJECTS);
  }

  /** {@code header}: hashed, ROUND_TRIP over the verbatim header bytes bean keeps (reject-only). */
  private static RuleMapping header() {
    return RuleMapping.roundTrip(
        "header",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java:248"
            + " (decodeDijkstra), as BlockView.java:240",
        input -> {
          BlockHeader h = BlockHeader.decodeDijkstra(oneItem(input));
          return h.rawHeader();
        },
        REJECTS);
  }

  /**
   * {@code header_body}: DECODE_ONLY. bean decodes a header_body only inside a header, so the
   * sample is the first element of {@code [sample, kes_signature]} with a hand-built 448-byte
   * signature, decoded by {@code BlockHeader.decodeDijkstra}.
   */
  private static RuleMapping headerBody() {
    return RuleMapping.decodeOnly(
        "header_body",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/BlockHeader.java:248"
            + " (decodeDijkstra -> readPraosFields :300)",
        "bean has no standalone header_body decoder and keeps only the verbatim header bytes",
        input -> {
          BlockHeader.decodeDijkstra(arr(oneItem(input), bstr(fill(448, 0x4b))));
          return null;
        },
        REJECTS);
  }
}
