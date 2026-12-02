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
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayEncoders;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MaryValueEncoder;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.StockCbor;
import com.zw3rk.bean.ledger.conway.StockShapes;
import com.zw3rk.bean.ledger.conway.StockTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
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
 * forces the typed views the Dijkstra-owned body keys (14, 23, 24, 25, 26) only preserve raw at
 * decode time, since the validator reads them lazily and a malformed one is a rejection of the
 * transaction. The block path decodes a transaction body with the Conway body decoder instead
 * ({@code ConwayBlockBody.java:241}, {@code pairAtMajor}) and contains a refusal to the one
 * transaction; it is the entry point of the {@code block_body} and {@code block} rules only.
 *
 * <p><b>Prototype generation.</b> The Dijkstra decoders read the armed Leios prototype generation,
 * {@code LeiosPrototype.active()}, which is {@code W35} unless configured. The dataset was
 * generated at ledger {@code 6176e413}, bean's pins are {@code a8202cd7f3} and {@code d93c6546};
 * the CDDL at the two revisions is compared in {@code conformance/cbor-dataset/README.md}.
 *
 * <p><b>Whole input.</b> The dataset's sample is one complete CBOR item; {@link
 * DijkstraDatasetWrappers#oneItem} refuses a sample with bytes after the item before it is
 * embedded, by throwing {@code WrapperRefusal}, which is outside every declared rejection type, so
 * the harness records such a sample as a CRASH, not a REJECT.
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
  static final LeiosPrototype PROTOTYPE = LeiosPrototype.W42;

  private static final String TX_ENTRY =
      "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTx.java:156"
          + " (decodeTransaction, via TxEnvelope.read at cbor/.../TxEnvelope.java:167)";

  private static final String NO_ENCODER =
      "bean keeps this value only as the verbatim bytes of its enclosing transaction part and has"
          + " no encoder for the decoded type";

  /**
   * One mapping per corpus rule. Production fixes the Dijkstra decoder version at 12 ({@code
   * TxEnvelope.DIJKSTRA_DECODER_VERSION}, {@code
   * com.zw3rk.bean.network.protocols.leios.LeiosSpecPin#ERA_PROTOCOL_MAJOR}) and 28 of the
   * rules run at it whatever the report says, so a report of another major is refused here rather
   * than silently measured at 12.
   */
  static List<RuleMapping> rules(EraContext ctx) {
    int pv = ctx.protocolMajor();
    if (pv != TxEnvelope.DIJKSTRA_DECODER_VERSION) {
      throw new IllegalArgumentException(
          "the Dijkstra mappings run at decoder version "
              + TxEnvelope.DIJKSTRA_DECODER_VERSION
              + ", the report says protocol major "
              + pv);
    }
    List<RuleMapping> m = new ArrayList<>();
    m.add(constrPlutusData());
    m.add(multiassetPositiveCoin());
    m.add(accountBalanceInterval());
    m.add(accountBalanceIntervals());
    m.add(addrKeyhash());
    m.add(address());
    m.add(alonzoTransactionOutput());
    m.add(anchorRule());
    m.add(assetName());
    m.add(auxiliaryData());
    m.add(auxiliaryDataArray());
    m.add(auxiliaryDataHash());
    m.add(auxiliaryDataMap());
    m.add(auxiliaryScripts());
    m.add(babbageTransactionOutput());
    m.add(bigInt());
    m.add(block());
    m.add(blockBody(pv));
    m.add(blockNumber());
    m.add(bootstrapWitness());
    m.add(boundedBytes());
    m.add(certificate());
    m.add(coin());
    m.add(committeeColdCredential());
    m.add(committeeHotCredential());
    m.add(constitution());
    m.add(costModels());
    m.add(credential());
    m.add(data());
    m.add(datumOption());
    m.add(dnsName());
    m.add(drep());
    m.add(drepCredential());
    m.add(drepVotingThresholds());
    m.add(ebAnnouncement());
    m.add(epoch());
    m.add(exUnitPrices());
    m.add(exUnits());
    m.add(govAction());
    m.add(govActionId());
    m.add(guardrailsScriptHash());
    m.add(hash28());
    m.add(hash32());
    m.add(header());
    m.add(headerBody());
    m.add(ipv4());
    m.add(ipv6());
    m.add(kesPeriod());
    m.add(kesVkey());
    m.add(language());
    m.add(majorProtocolVersion());
    m.add(metadata());
    m.add(metadatum());
    m.add(mint());
    m.add(nativeScript());
    m.add(networkId());
    m.add(nonnegativeInterval());
    m.add(nonzeroInt64());
    m.add(operationalCert());
    m.add(plutusData());
    m.add(plutusV1Script());
    m.add(plutusV2Script());
    m.add(plutusV3Script());
    m.add(policyId());
    m.add(poolKeyhash());
    m.add(poolMetadata());
    m.add(poolVotingThresholds());
    m.add(positiveCoin());
    m.add(proposalProcedure());
    m.add(protocolParamUpdate());
    m.add(protocolVersion());
    m.add(redeemers());
    m.add(relay());
    m.add(rewardAccountRule());
    m.add(script());
    m.add(scriptDataHash());
    m.add(scriptHash());
    m.add(signature());
    m.add(slot());
    m.add(stakeCredential());
    m.add(subTransactionBody());
    m.add(transaction());
    m.add(transactionBody());
    m.add(transactionId());
    m.add(transactionInput());
    m.add(transactionOutput());
    m.add(transactionWitnessSet());
    m.add(unitInterval());
    m.add(url());
    m.add(value());
    m.add(vkey());
    m.add(vkeywitness());
    m.add(voteRule());
    m.add(voter());
    m.add(votingProcedure());
    m.add(votingProcedures());
    m.add(vrfKeyhash());
    m.add(vrfVkey());
    m.add(withdrawals());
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

  /**
   * The re-encoding step of a ROUND_TRIP rule. The verdict (ACCEPT/REJECT) belongs to the wire
   * decoder that ran before it. When the encoder itself refuses a sample the decoder accepted it
   * returns no bytes, which the harness reports as a re-encoding divergence of a valid sample,
   * instead of throwing: a throw would count as a REJECT and hide that the decoder accepted a
   * mutated sample. Only the encoders' declared refusals are contained; anything else is a CRASH.
   */
  private static byte[] encoded(Supplier<byte[]> encoder) {
    try {
      return encoder.get();
    } catch (CborException | IllegalStateException | IllegalArgumentException refusedByEncoder) {
      return new byte[0];
    }
  }

  /**
   * A rule decoded inside a transaction, ROUND_TRIP: the verdict is the wire path ({@link
   * #decodeAll} of the sample in the position {@code wrap} gives it), then the re-encoding is
   * {@code StockCbor.reencode(shape, sample)} ({@code StockCbor.java:81}), bean's production
   * encoder of the stock node's {@code EncCBOR} for that type ({@code StockShapes}; the N2C reply
   * path, e.g. {@code StakingQueryCodec.java:759}). It reads the sample bytes itself and is not the
   * acceptance verdict, see {@link #encoded}.
   */
  private static RuleMapping viaTxStock(
      String rule, String entry, StockCbor.Shape shape, UnaryOperator<byte[]> wrap) {
    return RuleMapping.roundTrip(
        rule,
        entry + "; encoder StockCbor.reencode (ledger-conway StockCbor.java:81)",
        input -> {
          decodeAll(wrap.apply(oneItem(input)));
          return encoded(() -> StockCbor.reencode(shape, input));
        },
        REJECTS);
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

  /**
   * {@code transaction_input}: ROUND_TRIP, the one input of the body's key 0, re-encoded by {@code
   * ConwayEncoders.transactionInput} from the typed {@code Transaction.Input} (TxIn.hs:120-124, not
   * memoised).
   */
  private static RuleMapping transactionInput() {
    return viaTx(
        "transaction_input",
        TX_ENTRY + ", ConwayTx.decodeInputs (ledger-conway ConwayTx.java:1677)",
        null,
        in -> txWithBody(bodyWithInput(in)),
        d -> encoded(() -> ConwayEncoders.transactionInput(only(d.body().inputs(), "input"))));
  }

  /**
   * {@code transaction_output}: ROUND_TRIP, the one output of the body's key 1. The verdict is the
   * wire path; the re-encoding is {@code StockTxOut.encode} ({@code StockTxOut.java:76}), bean's
   * encoder of the reference's {@code EncCBOR BabbageTxOut}, applied to the output bytes taken from
   * the body as bean normalizes it. It re-reads those bytes itself.
   */
  private static RuleMapping transactionOutput() {
    return RuleMapping.roundTrip(
        "transaction_output",
        TX_ENTRY
            + ", ConwayTx.decodeOutputs (ledger-conway ConwayTx.java:1719); encoder"
            + " StockTxOut.encode (ledger-conway StockTxOut.java:76)",
        input -> {
          DijkstraTx.DecodedTransaction d = decodeAll(txWithBody(bodyWithOutput(oneItem(input))));
          CborReader r =
              new CborReader(
                  MemorySegment.ofArray(
                      TxPartGrammar.normalize(d.rawBody(), TxPartGrammar.Part.BODY)));
          r.readMapHeader();
          r.readUInt();
          r.readArrayHeader();
          r.readUInt();
          r.readArrayHeader();
          byte[] raw = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
          return encoded(() -> StockTxOut.encode(raw));
        },
        REJECTS);
  }

  /**
   * {@code value}: ROUND_TRIP, the value of the one output {@code [address, sample]}, re-encoded by
   * {@code MaryValueEncoder} (bean's byte-identical encoder of the reference's {@code EncCBOR
   * MaryValue}).
   */
  private static RuleMapping value() {
    return viaTx(
        "value",
        TX_ENTRY
            + ", ConwayOutputCodec.decodeSizedOutput (ledger-conway :125) reaching decodeValue"
            + " (:346)",
        null,
        in -> txWithBody(bodyWithOutput(arr(bstr(ADDR29), in))),
        d -> {
          List<Transaction.Output> outs = d.body().outputs();
          if (outs.size() != 1) {
            throw new IllegalStateException("expected one output, got " + outs.size());
          }
          return MaryValueEncoder.encode(outs.get(0).value());
        });
  }

  /**
   * {@code datum_option}: ROUND_TRIP, the datum of a babbage-form output ({@code 2: sample}),
   * re-encoded by {@code ConwayEncoders.datumOption} from the typed {@code OutputDatum}; the inline
   * data is bean's retained slice (memoised upstream, Plutus/Data.hs:151-152).
   */
  private static RuleMapping datumOption() {
    return viaTx(
        "datum_option",
        TX_ENTRY
            + ", ConwayOutputCodec.decodeDatumOption (ledger-conway ConwayOutputCodec.java:150)",
        null,
        in -> txWithBody(bodyWithOutput(outputWith(2, in))),
        d -> encoded(() -> ConwayEncoders.datumOption(only(d.body().outputs(), "output").datum())));
  }

  /**
   * {@code script}: ROUND_TRIP, the reference script of a babbage-form output ({@code 3}).
   * Production decodes it in {@code ConwayOutputCodec.decodeReferenceScript} (:207): it reads
   * {@code [type, script]}, decodes a native script, and returns {@code RefScript.NONE} on any
   * {@code RuntimeException}. That catch is why the wire path accepts every zapped script sample.
   *
   * <p>The re-encoding is {@code ConwayEncoders.referenceScript} from the typed script of the
   * output (Alonzo/Scripts.hs:709-726). The typed output reader keeps a native script that holds
   * the Dijkstra guard arm ({@code script_require_guard}, tag 6) as a hash only, so for such a
   * script the tree is built from the sample's script item by the production Dijkstra-version
   * native decoder, {@code NativeScript.decodeChecked(.., 12)} (the one that types witness-set
   * scripts, {@code ConwayTx.java:2268}), and written by {@code ConwayEncoders.nativeScriptItem}.
   */
  private static RuleMapping script() {
    return RuleMapping.roundTrip(
        "script",
        TX_ENTRY
            + ", script_ref arm (ledger-conway ConwayOutputCodec.java:207, decodeReferenceScript;"
            + " a RuntimeException there yields RefScript.NONE)",
        input -> {
          DijkstraTx.DecodedTransaction d =
              decodeAll(txWithBody(bodyWithOutput(outputWith(3, cborInCbor(oneItem(input))))));
          return encoded(
              () -> {
                Transaction.Output out = only(d.body().outputs(), "output");
                if (out.referenceScript() != null || out.referenceNativeScript() != null) {
                  return ConwayEncoders.referenceScript(out);
                }
                // the guard arm: typed by the Dijkstra witness decoder from the script item
                CborReader r = new CborReader(MemorySegment.ofArray(input));
                r.readArrayHeader();
                if (r.readUInt() != 0) {
                  throw new IllegalStateException("only a native script has no typed output");
                }
                byte[] script = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
                return ConwayEncoders.nativeScriptItem(
                    NativeScript.decodeChecked(script, TxEnvelope.DIJKSTRA_DECODER_VERSION));
              });
        },
        REJECTS);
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
        "for the script_require_guard subset (tag 6) the arm is deferred as a Dijkstra novelty"
            + " (DijkstraWitnessSet.recognise), leaving no typed NativeScriptWitness.rawScript to"
            + " take the hashed bytes from; for the other native scripts this reason does not"
            + " hold and a ROUND_TRIP would need a package-visible accessor in ledger-conway; "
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
        "the container's bytes are cut from the raw witness set by ScriptIntegrity.witnessPieces"
            + " (ledger-conway ScriptIntegrity.java:216), which is package-private so"
            + " ledger-dijkstra cannot call it; bean otherwise retains each redeemer's own bytes"
            + " (WitnessSet.Redeemer.redeemerCbor); the guarding tag 6 is a Dijkstra novelty"
            + " deferred by DijkstraWitnessSet.recognise",
        in -> txWithWitnessSet(map(uint(5), in)));
  }

  // ---- certificates, governance --------------------------------------------------------------

  /**
   * {@code certificates}: ROUND_TRIP, body key 4, re-encoded by {@code
   * ConwayEncoders.certificates}: the {@code OSet} of the decoded certificates, {@code #6.258} and
   * a sequence in insertion order, definite up to 23 elements and indefinite above, as {@code
   * encodeStrictSeq} writes it (Data/OSet/Strict.hs:112-113, Encoder.hs:442-468).
   */
  private static RuleMapping certificates() {
    return viaTx(
        "certificates",
        TX_ENTRY
            + ", ConwayTx.decodeCertificates (ledger-conway ConwayTx.java:822) after"
            + " DijkstraTx.requireNoRemovedCertificateTags",
        null,
        in -> txWithBody(bodyWith(4, in)),
        d -> encoded(() -> ConwayEncoders.certificates(d.body().certificates().certs())));
  }

  /**
   * {@code certificate}: ROUND_TRIP, the one certificate of body key 4, re-encoded by {@code
   * ConwayEncoders.certificate} from the typed {@code Cert} (DijkstraTxCert, Dijkstra/TxCert.hs:
   * 90-300, d93c6546: the deleg, pool and governance arms share Conway's wire shapes; pool
   * registration included, with the Leios key slot from decoder version 12).
   */
  private static RuleMapping certificate() {
    return viaTx(
        "certificate",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway ConwayTx.java:822)",
        null,
        in -> txWithBody(bodyWith(4, arr(in))),
        d ->
            encoded(
                () ->
                    ConwayEncoders.certificate(
                        only(d.body().certificates().certs(), "certificate"))));
  }

  /**
   * {@code drep}: ROUND_TRIP, the drep of a vote-delegation certificate (tag 9), re-encoded by
   * {@code ConwayEncoders.drep} from the typed {@code Cert.DRep} (DRep.hs:74-88, not memoised).
   */
  private static RuleMapping drep() {
    return viaTx(
        "drep",
        TX_ENTRY + ", ConwayTx.readDRep (ledger-conway ConwayTx.java:1192) in decodeCertificates",
        null,
        in -> txWithBody(bodyWith(4, arr(arr(uint(9), keyHashCredential(), in)))),
        d ->
            encoded(
                () -> {
                  Cert cert = only(d.body().certificates().certs(), "certificate");
                  if (cert instanceof Cert.DelegStaking g
                      && g.delegatee() instanceof Cert.Delegatee.Vote v) {
                    return ConwayEncoders.drep(v.drep());
                  }
                  throw new IllegalStateException(
                      "the wrapper certificate is not a vote delegation");
                }));
  }

  /** {@code relay}: ROUND_TRIP, the relay of a pool registration certificate (tag 3). */
  private static RuleMapping relay() {
    return viaTxStock(
        "relay",
        TX_ENTRY
            + ", ConwayTx.decodeRelay (ledger-conway ConwayTx.java:1236) in decodeCertificates;"
            + " encoder StockShapes.java:275 (RELAY)",
        StockShapes.RELAY,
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

  /**
   * {@code voting_procedure}: ROUND_TRIP, the one vote of a one-voter body key 19, re-encoded by
   * {@code ConwayEncoders.votingProcedure} from the typed {@code Vote} and {@code Anchor} that
   * {@code Governance.fromTxBody} builds (Procedures.hs:500-505, not memoised).
   */
  private static RuleMapping votingProcedure() {
    return viaTx(
        "voting_procedure",
        GOV_ENTRY + " -> decodeVotingProceduresWithAnchors (:441)",
        null,
        in ->
            txWithBody(
                bodyWith(19, map(arr(uint(0), bstr(H28)), map(arr(bstr(H32), uint(0)), in)))),
        d ->
            encoded(
                () -> {
                  Governance.TxGovernance gov = Governance.fromTxBody(d.rawBody());
                  Governance.Voter voter = onlyKey(gov.votes(), "voter");
                  Map<Governance.GovActionId, Governance.Vote> votes = gov.votes().get(voter);
                  Governance.GovActionId action = onlyKey(votes, "action");
                  Cert.Anchor anchor =
                      gov.voteAnchors().getOrDefault(voter, Map.of()).get(action); // null when nil
                  return ConwayEncoders.votingProcedure(votes.get(action), anchor);
                }));
  }

  /** {@code proposal_procedures}: DECODE_ONLY, body key 20. */
  private static RuleMapping proposalProcedures() {
    return governance(
        "proposal_procedures",
        GOV_ENTRY + " -> decodeProposalProcedures (:345)",
        NO_ENCODER + " (Governance.ProposalProcedure is a decoded summary)",
        in -> txWithBody(bodyWith(20, in)));
  }

  /**
   * {@code proposal_procedure}: ROUND_TRIP, the one proposal of body key 20. The verdict is the
   * wire path, which runs {@code Governance.fromTxBody}, then the re-encoding is {@code
   * StockShapes.PROPOSAL_PROCEDURE} ({@code StockShapes.java:174}).
   */
  private static RuleMapping proposalProcedure() {
    return viaTxStock(
        "proposal_procedure",
        GOV_ENTRY + " -> decodeProposalProcedure (:417)",
        StockShapes.PROPOSAL_PROCEDURE,
        in -> txWithBody(bodyWith(20, arr(in))));
  }

  /**
   * {@code gov_action}: ROUND_TRIP, the action of the one proposal of body key 20, re-encoded by
   * {@code StockShapes.GOV_ACTION} ({@code StockShapes.java:155}).
   */
  private static RuleMapping govAction() {
    return viaTxStock(
        "gov_action",
        GOV_ENTRY + " -> decodeGovAction (:470)",
        StockShapes.GOV_ACTION,
        in -> txWithBody(bodyWith(20, arr(DijkstraDatasetWrappers.proposalProcedure(in)))));
  }

  /**
   * {@code protocol_param_update}: ROUND_TRIP, the update of a parameter-change action. The verdict
   * is the wire path only: {@code DijkstraTx.decodeTransaction} reads the body through {@code
   * TxEnvelope.read}, whose grammar walk types the update as {@code DecCBOR (PParamsUpdate era)}
   * does ({@code PParamUpdateGrammar}, T2-I); {@code Governance.fromTxBody} then keeps it as bytes.
   * The re-encoding is {@code StockShapes.PPARAMS_UPDATE} ({@code StockShapes.java:142}).
   *
   * <p>{@code EnactedParamUpdate.decode} reads the update with the same typed reader at enactment,
   * inside {@code catch (RuntimeException)} that logs and skips ({@code
   * LedgerState.java:2453-2462}).
   */
  private static RuleMapping protocolParamUpdate() {
    return viaTxStock(
        "protocol_param_update",
        GOV_ENTRY
            + " -> typed by TxPartGrammar (PParamUpdateGrammar), kept as bytes by decodeGovAction",
        StockShapes.PPARAMS_UPDATE,
        in ->
            txWithBody(
                bodyWith(20, arr(DijkstraDatasetWrappers.proposalProcedure(parameterChange(in))))));
  }

  /**
   * {@code cost_models}: ROUND_TRIP. A Dijkstra transaction carries cost models only as key 18 of a
   * parameter-change update, whose grammar walk types key 18 (T2-I), so the sample is embedded
   * there and the verdict is the wire path. The re-encoding is {@code StockShapes.COST_MODELS}
   * ({@code StockShapes.java:89}). {@code CostModels.decode} ({@code CostModels.java:82}), which no
   * transaction reaches (the node's {@code SnapshotLoader.java:271} and {@code
   * PreConwayPParamUpdate.java:187} do), is not the verdict; its results are a separate finding.
   */
  private static RuleMapping costModels() {
    return viaTxStock(
        "cost_models",
        GOV_ENTRY + " -> typed by TxPartGrammar (PParamUpdateGrammar) as key 18 of the update",
        StockShapes.COST_MODELS,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(
                        DijkstraDatasetWrappers.proposalProcedure(
                            parameterChange(map(uint(18), in)))))));
  }

  /**
   * {@code credential}: ROUND_TRIP, the one decoder the three Dijkstra credential-keyed body fields
   * share ({@code DijkstraCredentials.decode}), re-encoded by {@code StockShapes.CREDENTIAL}
   * ({@code StockShapes.java:67}). The sample is read at the cursor of a reader and must consume
   * the whole input.
   */
  private static RuleMapping credential() {
    return RuleMapping.roundTrip(
        "credential",
        "ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraCredentials.java:59"
            + " (decode); encoder StockCbor.reencode (ledger-conway StockCbor.java:81)",
        input -> {
          CborReader r = new CborReader(MemorySegment.ofArray(input));
          DijkstraCredentials.decode(r);
          if (r.hasRemaining()) {
            throw new IllegalStateException("bytes after the credential item");
          }
          return encoded(() -> StockCbor.reencode(StockShapes.CREDENTIAL, input));
        },
        REJECTS);
  }

  // ---- blocks --------------------------------------------------------------------------------

  /**
   * {@code block_body}: DECODE_ONLY, the CIP-176 non-segregated body of a Dijkstra block through
   * {@code ConwayBlockBody.decodeNonSegregated} at the report's protocol major, the entry the
   * follower uses ({@code ConwayShapedBody.of}).
   *
   * <p><b>A transaction no decoder reads refuses the block.</b> The body decoder asks the Conway
   * decoder first and, when that refuses a transaction, the Dijkstra one ({@code
   * ConwayBlockBody.pairAtMajor}, {@code TxLevelProjection.requireEraDecodes}): a refusal of both
   * fails the body, as the Haskell decoder fails it ({@code decodeSeq decodeDijkstraTopTxInBlock},
   * cardano-ledger {@code a8202cd7f3} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-201}). A transaction
   * only the Dijkstra decoder reads is kept as raw parts ({@code decoded() == false}) and the body
   * decodes: the node adopts that block and its fold sites project or count the transaction, so the
   * mapping reports ACCEPT for it.
   *
   * <p><b>The judge is passed explicitly.</b> {@link DijkstraTxLevels#INSTANCE} is what the node
   * arms at boot ({@code BootConfigStage}). This harness arms nothing, and the default of such a
   * process ({@code TxLevelProjection.CONWAY}) lets the Conway refusal stand, which would refuse
   * every sample that carries a {@code sub_transactions} hierarchy where the node keeps it. The
   * judge decodes under the process's armed {@code LeiosPrototype}, here the default {@code W35},
   * not under {@link #PROTOTYPE}: the one Dijkstra decode of this harness that is not passed its
   * generation. Measured under {@code W36} as well, every verdict of both block rules is the same
   * and only the first refusal of a sample differs (README, <em>Context</em>).
   */
  private static RuleMapping blockBody(int protocolMajor) {
    return RuleMapping.decodeOnly(
        "block_body",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:519"
            + " (decodeNonSegregated under an explicit era judge), as consensus"
            + " ConwayShapedBody.java:88; the judge is"
            + " ledger-dijkstra/src/main/java/com/zw3rk/bean/ledger/dijkstra/DijkstraTxLevels.java:88"
            + " (requireEraDecodes)",
        "DijkstraNonSegregatedBody serialises a body from bean's own transaction parts at forge"
            + " time; there is no path from a decoded ConwayBlockBody back to bytes",
        input -> {
          ConwayBlockBody.decodeNonSegregated(
              oneItem(input), protocolMajor, DijkstraTxLevels.INSTANCE);
          return null;
        },
        REJECTS);
  }

  /**
   * {@code block}: DECODE_ONLY, reject-only in the dataset. The sample is wrapped as the Dijkstra
   * arm of a {@code cardanoBlock} ({@code [8, block]}) and decoded as a fetched block is: {@code
   * BlockView.decode} (header, body segments) then {@code ConwayShapedBody.of} (the transactions),
   * under the same explicit judge as {@code block_body} and with {@code strictWireEnforce = false},
   * as the one-argument {@code ConwayShapedBody.of(view)} has it (the strict wire checks apply only
   * to a Conway block, not to a Dijkstra one). A transaction no decoder reads refuses the block.
   */
  private static RuleMapping block() {
    return RuleMapping.decodeOnly(
        "block",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockView.java:209"
            + " (decode), then"
            + " consensus/src/main/java/com/zw3rk/bean/consensus/runtime/ConwayShapedBody.java:84"
            + " (of, under an explicit era judge)",
        "bean has no block encoder on this path and the dataset has no valid block sample",
        input -> {
          byte[] bare =
              concat(new byte[] {(byte) 0x82}, uint(BlockView.DIJKSTRA_BLOCK), oneItem(input));
          BlockView view = BlockView.decode(bare);
          view.requireParsed();
          ConwayShapedBody.of(view, false, DijkstraTxLevels.INSTANCE);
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

  // ---- leaf and sub-component rules ----------------------------------------------------------

  private static RuleMapping constrPlutusData() {
    return decodeOnlyViaTx(
        "%constr<plutus_data>",
        TX_ENTRY + ", witness set key 4 (ledger-conway ConwayTx.java:1782)",
        NO_ENCODER,
        in -> {
          if (in.length == 0 || (in[0] & 0xE0) != 0xC0) {
            throw new CborException("%constr<plutus_data> must be a CBOR tag");
          }
          return txWithWitnessSet(map(uint(4), arr(in)));
        });
  }

  private static RuleMapping multiassetPositiveCoin() {
    return decodeOnlyViaTx(
        "%multiasset<positive_coin>",
        TX_ENTRY + ", ConwayOutputCodec.decodeMultiAsset (ledger-conway :395)",
        NO_ENCODER,
        in -> txWithBody(bodyWithOutput(arr(bstr(ADDR29), arr(uint(0), in)))));
  }

  private static RuleMapping addrKeyhash() {
    return decodeOnlyViaTx(
        "addr_keyhash",
        TX_ENTRY + ", ConwayCbor.readCredential (ledger-conway :143) via certificate tag 2",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(2), arr(uint(0), in), bstr(H28))))));
  }

  private static RuleMapping address() {
    return decodeOnlyViaTx(
        "address",
        TX_ENTRY + ", Addresses.outputAddressViolation (ledger-conway :110) via output 0",
        NO_ENCODER,
        in -> {
          CborReader r = new CborReader(MemorySegment.ofArray(in));
          byte[] bytes = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
          String violation = Addresses.outputAddressViolation(bytes, TxEnvelope.DIJKSTRA_DECODER_VERSION);
          if (violation != null) {
            throw new IllegalStateException(violation);
          }
          return txWithBody(bodyWithOutput(arr(in, uint(0))));
        });
  }

  private static RuleMapping alonzoTransactionOutput() {
    return decodeOnlyViaTx(
        "alonzo_transaction_output",
        TX_ENTRY + ", ConwayOutputCodec.decodeSizedOutput (ledger-conway :125, array form)",
        NO_ENCODER,
        in -> {
          if (in.length > 0 && (in[0] & 0xE0) == 0xA0) {
            throw new IllegalStateException("alonzo_transaction_output must be array form");
          }
          return txWithBody(bodyWithOutput(in));
        });
  }

  private static RuleMapping anchorRule() {
    return governance(
        "anchor",
        GOV_ENTRY + " -> decodeProposalProcedure (:417)",
        NO_ENCODER,
        in -> txWithBody(bodyWith(20, arr(arr(uint(0), bstr(H29), arr(uint(6)), in)))));
  }

  private static RuleMapping assetName() {
    return decodeOnlyViaTx(
        "asset_name",
        TX_ENTRY + ", ConwayOutputCodec.decodeMultiAsset (ledger-conway :395) via body key 9",
        NO_ENCODER,
        in -> txWithBody(bodyWith(9, map(bstr(H28), map(in, uint(1))))));
  }

  private static RuleMapping auxiliaryDataArray() {
    return decodeOnlyViaTx(
        "auxiliary_data_array",
        TX_ENTRY + ", aux slot read at decoder version 12 (DijkstraTx.java:190)",
        NO_ENCODER,
        in -> {
          if (in.length == 0 || (in[0] & 0xE0) != 0x80) {
            throw new IllegalStateException("auxiliary_data_array must be a CBOR array");
          }
          return txWithAuxiliaryData(in);
        });
  }

  private static RuleMapping auxiliaryDataHash() {
    return decodeOnlyViaTx(
        "auxiliary_data_hash",
        TX_ENTRY + ", ConwayTx.decodeBody0 (ledger-conway :823) via body key 7",
        NO_ENCODER,
        in -> txWithBody(bodyWith(7, in)));
  }

  private static RuleMapping auxiliaryDataMap() {
    return decodeOnlyViaTx(
        "auxiliary_data_map",
        TX_ENTRY + ", aux slot read at decoder version 12 (DijkstraTx.java:190)",
        NO_ENCODER,
        in -> {
          CborReader r = new CborReader(MemorySegment.ofArray(in));
          if (r.peekMajorType() != 6 || r.readTag() != 259) {
            throw new IllegalStateException("auxiliary_data_map must be #6.259");
          }
          return txWithAuxiliaryData(in);
        });
  }

  private static RuleMapping auxiliaryScripts() {
    return decodeOnlyViaTx(
        "auxiliary_scripts",
        TX_ENTRY + ", TxAuxDataGrammar (cbor TxAuxDataGrammar.java:50)",
        NO_ENCODER,
        in -> txWithAuxiliaryData(arr(EMPTY_MAP, in)));
  }

  private static RuleMapping babbageTransactionOutput() {
    return decodeOnlyViaTx(
        "babbage_transaction_output",
        TX_ENTRY + ", ConwayOutputCodec.decodeSizedOutput (ledger-conway :125, map form)",
        NO_ENCODER,
        in -> {
          if (in.length == 0 || (in[0] & 0xE0) != 0xA0) {
            throw new IllegalStateException("babbage_transaction_output must be map form");
          }
          return txWithBody(bodyWithOutput(in));
        });
  }

  private static RuleMapping bigInt() {
    return decodeOnlyViaTx(
        "big_int",
        TX_ENTRY + ", PlutusDataGrammar (cbor PlutusDataGrammar.java:40) via witness set key 4",
        NO_ENCODER,
        in -> {
          CborReader r = new CborReader(MemorySegment.ofArray(in));
          int mt = r.peekMajorType();
          if (mt == 6) {
            long tag = r.readTag();
            if (tag != 2 && tag != 3) {
              throw new CborException("big_int tag must be 2 or 3");
            }
          } else if (mt != 0 && mt != 1) {
            throw new CborException("big_int must be an integer or bignum");
          }
          return txWithWitnessSet(map(uint(4), arr(in)));
        });
  }

  private static RuleMapping blockNumber() {
    return RuleMapping.decodeOnly(
        "block_number",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/PraosHeaderCodec.java:335"
            + " (read -> blockNo)",
        NO_ENCODER,
        input -> {
          BlockHeader.decodeDijkstra(headerWithBodyField(0, oneItem(input)));
          return null;
        },
        REJECTS);
  }

  private static RuleMapping bootstrapWitness() {
    return decodeOnlyViaTx(
        "bootstrap_witness",
        TX_ENTRY + ", ConwayTx.decodeBootstrapWitnesses (ledger-conway :2063) via witness key 2",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(2), arr(in))));
  }

  private static RuleMapping boundedBytes() {
    return decodeOnlyViaTx(
        "bounded_bytes",
        TX_ENTRY + ", PlutusDataGrammar (cbor PlutusDataGrammar.java:40) via witness set key 4",
        NO_ENCODER,
        in -> {
          if (in.length == 0 || (in[0] & 0xE0) != 0x40) {
            throw new CborException("bounded_bytes must be a byte string");
          }
          return txWithWitnessSet(map(uint(4), arr(in)));
        });
  }

  private static RuleMapping coin() {
    return decodeOnlyViaTx(
        "coin",
        TX_ENTRY + ", ConwayOutputCodec.decodeValue (ledger-conway :346) via output 0",
        NO_ENCODER,
        in -> {
          if (in.length == 0 || (in[0] & 0xE0) != 0x00) {
            throw new CborException("coin must be an unsigned integer");
          }
          return txWithBody(bodyWithOutput(arr(bstr(ADDR29), in)));
        });
  }

  private static RuleMapping committeeColdCredential() {
    return decodeOnlyViaTx(
        "committee_cold_credential",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway :822) via certificate tag 14",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(14), in, keyHashCredential())))));
  }

  private static RuleMapping committeeHotCredential() {
    return decodeOnlyViaTx(
        "committee_hot_credential",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway :822) via certificate tag 14",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(14), keyHashCredential(), in)))));
  }

  private static RuleMapping constitution() {
    return governance(
        "constitution",
        GOV_ENTRY + " -> decodeGovAction (:470, new_constitution)",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(DijkstraDatasetWrappers.proposalProcedure(arr(uint(5), NIL, in))))));
  }

  private static RuleMapping data() {
    return decodeOnlyViaTx(
        "data",
        TX_ENTRY + ", ConwayOutputCodec.decodeDatumOption (ledger-conway :150) via output key 2",
        NO_ENCODER,
        in -> txWithBody(bodyWithOutput(outputWith(2, arr(uint(1), in)))));
  }

  private static RuleMapping dnsName() {
    return decodeOnlyViaTx(
        "dns_name",
        TX_ENTRY + ", ConwayTx.decodeRelay (ledger-conway :1236) via single_host_name relay",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(poolRegistrationWithRelay(arr(uint(1), NIL, in))))));
  }

  private static RuleMapping drepCredential() {
    return decodeOnlyViaTx(
        "drep_credential",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway :822) via certificate tag 16",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(16), in, uint(0), NIL)))));
  }

  private static RuleMapping drepVotingThresholds() {
    return decodeOnlyViaTx(
        "drep_voting_thresholds",
        GOV_ENTRY + " -> PParamUpdateGrammar (cbor PParamUpdateGrammar.java:50) key 26",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(
                        DijkstraDatasetWrappers.proposalProcedure(
                            parameterChange(map(uint(26), in)))))));
  }

  private static RuleMapping ebAnnouncement() {
    return RuleMapping.decodeOnly(
        "eb_announcement",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/PraosHeaderCodec.java:392"
            + " (read -> eb_references_announcement)",
        NO_ENCODER,
        input -> {
          byte[] item = oneItem(input);
          if (item.length == 1 && (item[0] & 0xFF) == 0xF6) {
            throw new IllegalStateException("nil is the absent slot, not an eb_announcement");
          }
          CborReader r = new CborReader(MemorySegment.ofArray(headerWithBodyField(11, item)));
          PraosHeaderCodec.read(r, BlockHeader.DIJKSTRA_ERA, PraosHeaderCodec.Rules.W41);
          if (r.hasRemaining()) {
            throw new CborException("trailing bytes after header");
          }
          return null;
        },
        REJECTS);
  }

  private static RuleMapping epoch() {
    return decodeOnlyViaTx(
        "epoch",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway :822) via certificate tag 4",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(4), bstr(H28), in)))));
  }

  private static RuleMapping exUnitPrices() {
    return decodeOnlyViaTx(
        "ex_unit_prices",
        GOV_ENTRY + " -> PParamUpdateGrammar (cbor PParamUpdateGrammar.java:50) key 19",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(
                        DijkstraDatasetWrappers.proposalProcedure(
                            parameterChange(map(uint(19), in)))))));
  }

  private static RuleMapping exUnits() {
    return decodeOnlyViaTx(
        "ex_units",
        TX_ENTRY + ", ConwayTx.decodeRedeemers (ledger-conway :1919) via witness set key 5",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(5), map(arr(uint(0), uint(0)), arr(uint(0), in)))));
  }

  private static RuleMapping govActionId() {
    return governance(
        "gov_action_id",
        GOV_ENTRY + " -> decodeVotingProceduresWithAnchors (:441)",
        NO_ENCODER,
        in -> txWithBody(bodyWith(19, map(arr(uint(0), bstr(H28)), map(in, arr(uint(0), NIL))))));
  }

  private static RuleMapping guardrailsScriptHash() {
    return governance(
        "guardrails_script_hash",
        GOV_ENTRY + " -> decodeGovAction (:470, new_constitution)",
        NO_ENCODER,
        in -> {
          if (in.length == 1 && (in[0] & 0xFF) == 0xF6) {
            throw new IllegalStateException("nil is the absent slot, not a guardrails_script_hash");
          }
          return txWithBody(
              bodyWith(
                  20,
                  arr(
                      DijkstraDatasetWrappers.proposalProcedure(
                          arr(uint(5), NIL, arr(anchor(), in))))));
        });
  }

  private static RuleMapping hash28() {
    return decodeOnlyViaTx(
        "hash28",
        TX_ENTRY + ", ConwayCbor.readCredential (ledger-conway :143) via certificate tag 2",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(2), arr(uint(0), in), bstr(H28))))));
  }

  private static RuleMapping hash32() {
    return decodeOnlyViaTx(
        "hash32",
        TX_ENTRY + ", ConwayTx.decodeBody0 (ledger-conway :823) via body key 7",
        NO_ENCODER,
        in -> txWithBody(bodyWith(7, in)));
  }

  private static RuleMapping ipv4() {
    return decodeOnlyViaTx(
        "ipv4",
        TX_ENTRY + ", ConwayTx.decodeRelay (ledger-conway :1236) via single_host_addr relay",
        NO_ENCODER,
        in -> {
          if (in.length == 1 && (in[0] & 0xFF) == 0xF6) {
            throw new IllegalStateException("nil is the absent slot, not an ipv4");
          }
          return txWithBody(
              bodyWith(4, arr(poolRegistrationWithRelay(arr(uint(0), NIL, in, NIL)))));
        });
  }

  private static RuleMapping ipv6() {
    return decodeOnlyViaTx(
        "ipv6",
        TX_ENTRY + ", ConwayTx.decodeRelay (ledger-conway :1236) via single_host_addr relay",
        NO_ENCODER,
        in -> {
          if (in.length == 1 && (in[0] & 0xFF) == 0xF6) {
            throw new IllegalStateException("nil is the absent slot, not an ipv6");
          }
          return txWithBody(
              bodyWith(4, arr(poolRegistrationWithRelay(arr(uint(0), NIL, NIL, in)))));
        });
  }

  private static RuleMapping kesPeriod() {
    return RuleMapping.decodeOnly(
        "kes_period",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/PraosHeaderCodec.java:367"
            + " (read -> kesPeriod)",
        NO_ENCODER,
        input -> {
          BlockHeader.decodeDijkstra(headerWithOcertField(2, oneItem(input)));
          return null;
        },
        REJECTS);
  }

  private static RuleMapping kesVkey() {
    return RuleMapping.decodeOnly(
        "kes_vkey",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/PraosHeaderCodec.java:365"
            + " (read -> hotVkey)",
        NO_ENCODER,
        input -> {
          BlockHeader.decodeDijkstra(headerWithOcertField(0, oneItem(input)));
          return null;
        },
        REJECTS);
  }

  private static RuleMapping language() {
    return decodeOnlyViaTx(
        "language",
        GOV_ENTRY + " -> PParamUpdateGrammar (cbor PParamUpdateGrammar.java:50) key 18",
        NO_ENCODER,
        in -> {
          CborReader r = new CborReader(MemorySegment.ofArray(in));
          if (r.peekMajorType() != 0) {
            throw new CborException("language must be an unsigned integer");
          }
          long lang = r.readUInt();
          if (lang < 0 || lang > 3) {
            throw new IllegalStateException("unknown Plutus language in Dijkstra: " + lang);
          }
          return txWithBody(
              bodyWith(
                  20,
                  arr(
                      DijkstraDatasetWrappers.proposalProcedure(
                          parameterChange(map(uint(18), map(in, arr(uint(1)))))))));
        });
  }

  private static RuleMapping majorProtocolVersion() {
    return governance(
        "major_protocol_version",
        GOV_ENTRY + " -> decodeGovAction (:470, hard_fork_initiation_action)",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(
                        DijkstraDatasetWrappers.proposalProcedure(
                            arr(uint(1), NIL, arr(in, uint(0))))))));
  }

  private static RuleMapping metadata() {
    return decodeOnlyViaTx(
        "metadata",
        TX_ENTRY + ", ConwayTx.walkMetadata (ledger-conway :389)",
        NO_ENCODER,
        in -> {
          if (in.length == 0 || (in[0] & 0xE0) != 0xA0) {
            throw new IllegalStateException("metadata must be a CBOR map");
          }
          return txWithAuxiliaryData(in);
        });
  }

  private static RuleMapping metadatum() {
    return decodeOnlyViaTx(
        "metadatum",
        TX_ENTRY + ", ConwayTx.walkMetadataLeaves (ledger-conway :412)",
        NO_ENCODER,
        in -> txWithAuxiliaryData(map(uint(0), in)));
  }

  private static RuleMapping mint() {
    return decodeOnlyViaTx(
        "mint",
        TX_ENTRY + ", ConwayOutputCodec.decodeMultiAsset (ledger-conway :395) via body key 9",
        NO_ENCODER,
        in -> txWithBody(bodyWith(9, in)));
  }

  private static RuleMapping networkId() {
    return decodeOnlyViaTx(
        "network_id",
        TX_ENTRY + ", ConwayTx.decodeBody0 (ledger-conway :843) via body key 15",
        NO_ENCODER,
        in -> txWithBody(bodyWith(15, in)));
  }

  private static RuleMapping nonnegativeInterval() {
    return decodeOnlyViaTx(
        "nonnegative_interval",
        GOV_ENTRY + " -> PParamUpdateGrammar (cbor PParamUpdateGrammar.java:114) key 9",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(
                        DijkstraDatasetWrappers.proposalProcedure(
                            parameterChange(map(uint(9), in)))))));
  }

  private static RuleMapping nonzeroInt64() {
    return decodeOnlyViaTx(
        "nonzero_int64",
        TX_ENTRY + ", ConwayOutputCodec.decodeMultiAsset (ledger-conway :395) via body key 9",
        NO_ENCODER,
        in -> txWithBody(bodyWith(9, map(bstr(H28), map(bstr(new byte[0]), in)))));
  }

  private static RuleMapping operationalCert() {
    return RuleMapping.decodeOnly(
        "operational_cert",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/PraosHeaderCodec.java:364"
            + " (read -> operational_cert)",
        NO_ENCODER,
        input -> {
          BlockHeader.decodeDijkstra(headerWithBodyField(8, oneItem(input)));
          return null;
        },
        REJECTS);
  }

  private static RuleMapping plutusV1Script() {
    return decodeOnlyViaTx(
        "plutus_v1_script",
        TX_ENTRY + ", ConwayTx.decodeWitnessSet (ledger-conway :1765) via witness key 3",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(3), arr(in))));
  }

  private static RuleMapping plutusV2Script() {
    return decodeOnlyViaTx(
        "plutus_v2_script",
        TX_ENTRY + ", ConwayTx.decodeWitnessSet (ledger-conway :1809) via witness key 6",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(6), arr(in))));
  }

  private static RuleMapping plutusV3Script() {
    return decodeOnlyViaTx(
        "plutus_v3_script",
        TX_ENTRY + ", ConwayTx.decodeWitnessSet (ledger-conway :1810) via witness key 7",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(7), arr(in))));
  }

  private static RuleMapping policyId() {
    return decodeOnlyViaTx(
        "policy_id",
        TX_ENTRY + ", ConwayOutputCodec.decodeMultiAsset (ledger-conway :395) via body key 9",
        NO_ENCODER,
        in -> txWithBody(bodyWith(9, map(in, map(bstr(new byte[0]), uint(1))))));
  }

  private static RuleMapping poolKeyhash() {
    return decodeOnlyViaTx(
        "pool_keyhash",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway :822) via certificate tag 2",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(2), keyHashCredential(), in)))));
  }

  private static RuleMapping poolMetadata() {
    return decodeOnlyViaTx(
        "pool_metadata",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway :822) via certificate tag 3",
        NO_ENCODER,
        in -> {
          if (in.length == 1 && (in[0] & 0xFF) == 0xF6) {
            throw new IllegalStateException("nil is the absent slot, not a pool_metadata");
          }
          return txWithBody(bodyWith(4, arr(poolRegistrationWithField(9, in))));
        });
  }

  private static RuleMapping poolVotingThresholds() {
    return decodeOnlyViaTx(
        "pool_voting_thresholds",
        GOV_ENTRY + " -> PParamUpdateGrammar (cbor PParamUpdateGrammar.java:50) key 25",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(
                        DijkstraDatasetWrappers.proposalProcedure(
                            parameterChange(map(uint(25), in)))))));
  }

  private static RuleMapping positiveCoin() {
    return decodeOnlyViaTx(
        "positive_coin",
        TX_ENTRY + ", ConwayTx.decodeBody0 (ledger-conway :913) via body key 22",
        NO_ENCODER,
        in -> txWithBody(bodyWith(22, in)));
  }

  private static RuleMapping protocolVersion() {
    return governance(
        "protocol_version",
        GOV_ENTRY + " -> decodeGovAction (:470, hard_fork_initiation_action)",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(20, arr(DijkstraDatasetWrappers.proposalProcedure(arr(uint(1), NIL, in))))));
  }

  private static RuleMapping rewardAccountRule() {
    return decodeOnlyViaTx(
        "reward_account",
        TX_ENTRY + ", ConwayTx.readPoolRewardAccount (ledger-conway :2006) via certificate tag 3",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(poolRegistrationWithField(6, in)))));
  }

  private static RuleMapping scriptDataHash() {
    return decodeOnlyViaTx(
        "script_data_hash",
        TX_ENTRY + ", ConwayTx.decodeBody0 (ledger-conway :836) via body key 11",
        NO_ENCODER,
        in -> txWithBody(bodyWith(11, in)));
  }

  private static RuleMapping scriptHash() {
    return decodeOnlyViaTx(
        "script_hash",
        TX_ENTRY + ", ConwayCbor.readCredential (ledger-conway :143) via certificate tag 2",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(2), arr(uint(1), in), bstr(H28))))));
  }

  private static RuleMapping signature() {
    return decodeOnlyViaTx(
        "signature",
        TX_ENTRY + ", ConwayTx.decodeVkeyWitnesses (ledger-conway :2033) via witness key 0",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(0), arr(arr(bstr(H32), in)))));
  }

  private static RuleMapping slot() {
    return RuleMapping.decodeOnly(
        "slot",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/PraosHeaderCodec.java:336"
            + " (read -> slot)",
        NO_ENCODER,
        input -> {
          BlockHeader.decodeDijkstra(headerWithBodyField(1, oneItem(input)));
          return null;
        },
        REJECTS);
  }

  private static RuleMapping stakeCredential() {
    return decodeOnlyViaTx(
        "stake_credential",
        TX_ENTRY + ", ConwayCbor.readCredential (ledger-conway :143) via certificate tag 2",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(arr(uint(2), in, bstr(H28))))));
  }

  private static RuleMapping transactionId() {
    return decodeOnlyViaTx(
        "transaction_id",
        TX_ENTRY + ", ConwayTx.decodeInputs (ledger-conway :1677) via body key 0",
        NO_ENCODER,
        in -> txWithBody(bodyWithInput(arr(in, uint(0)))));
  }

  private static RuleMapping unitInterval() {
    return decodeOnlyViaTx(
        "unit_interval",
        GOV_ENTRY + " -> PParamUpdateGrammar (cbor PParamUpdateGrammar.java:50) key 10",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    20,
                    arr(
                        DijkstraDatasetWrappers.proposalProcedure(
                            parameterChange(map(uint(10), in)))))));
  }

  private static RuleMapping url() {
    return governance(
        "url",
        GOV_ENTRY + " -> decodeProposalProcedure (:417)",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(20, arr(arr(uint(0), bstr(H29), arr(uint(6)), arr(in, bstr(H32)))))));
  }

  private static RuleMapping vkey() {
    return decodeOnlyViaTx(
        "vkey",
        TX_ENTRY + ", ConwayTx.decodeVkeyWitnesses (ledger-conway :2033) via witness key 0",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(0), arr(arr(in, bstr(fill(64, 0x41)))))));
  }

  private static RuleMapping vkeywitness() {
    return decodeOnlyViaTx(
        "vkeywitness",
        TX_ENTRY + ", ConwayTx.decodeVkeyWitnesses (ledger-conway :2033) via witness key 0",
        NO_ENCODER,
        in -> txWithWitnessSet(map(uint(0), arr(in))));
  }

  private static RuleMapping voteRule() {
    return governance(
        "vote",
        GOV_ENTRY + " -> decodeVotingProceduresWithAnchors (:441)",
        NO_ENCODER,
        in ->
            txWithBody(
                bodyWith(
                    19, map(arr(uint(0), bstr(H28)), map(arr(bstr(H32), uint(0)), arr(in, NIL))))));
  }

  private static RuleMapping voter() {
    return governance(
        "voter",
        GOV_ENTRY + " -> decodeVotingProceduresWithAnchors (:441)",
        NO_ENCODER,
        in -> txWithBody(bodyWith(19, map(in, map(arr(bstr(H32), uint(0)), arr(uint(0), NIL))))));
  }

  private static RuleMapping vrfKeyhash() {
    return decodeOnlyViaTx(
        "vrf_keyhash",
        TX_ENTRY + ", ConwayTx.decodeCertificates (ledger-conway :822) via certificate tag 3",
        NO_ENCODER,
        in -> txWithBody(bodyWith(4, arr(poolRegistrationWithField(2, in)))));
  }

  private static RuleMapping vrfVkey() {
    return RuleMapping.decodeOnly(
        "vrf_vkey",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/PraosHeaderCodec.java:345"
            + " (read -> vrfVkey)",
        NO_ENCODER,
        input -> {
          BlockHeader.decodeDijkstra(headerWithBodyField(4, oneItem(input)));
          return null;
        },
        REJECTS);
  }

  private static RuleMapping withdrawals() {
    return decodeOnlyViaTx(
        "withdrawals",
        TX_ENTRY + ", ConwayTx.sumWithdrawals (ledger-conway :1341) via body key 5",
        NO_ENCODER,
        in -> txWithBody(bodyWith(5, in)));
  }
}
