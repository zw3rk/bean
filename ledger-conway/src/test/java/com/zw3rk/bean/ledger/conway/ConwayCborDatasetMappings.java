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
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.ConwayTx.DecodedTransaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The Conway rules of the CBOR dataset and how each is run against bean (CBD rules 6 and 7): one
 * explicit entry per rule of the corpus, in the dataset's own order. Wrappers: {@link
 * ConwayCborDatasetWrappers}; hand-built proof of each wrapper: {@code ConwayCborDatasetRulesTest}.
 *
 * <p><b>Rejection types.</b> bean's Conway decoders signal malformed bytes with {@link
 * IllegalStateException} (a failed grammar check, e.g. {@code ConwayOutputCodec.java:352}), {@link
 * IllegalArgumentException} (a value-type invariant, e.g. {@code Credential.java:31}) and {@link
 * CborException} (the reader). Anything else a decoder throws is a CRASH.
 *
 * <p><b>Whole input.</b> The dataset's sample is one complete CBOR item. Where bean's entry point
 * decodes a larger structure, the sample is embedded in the smallest wrapper that reaches the entry
 * point, and the mapping rejects a sample whose bytes are not exactly the embedded item.
 */
final class ConwayCborDatasetMappings {

  private ConwayCborDatasetMappings() {}

  @SuppressWarnings("unchecked")
  private static final Class<? extends Throwable>[] REJECTS =
      new Class[] {
        IllegalStateException.class, IllegalArgumentException.class, CborException.class
      };

  private static final String TX_ENTRY =
      "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:134"
          + " (decodeTransaction(byte[], int): the TxSubmission2/mempool wire decoder, through"
          + " cbor/src/main/java/com/zw3rk/bean/cbor/TxEnvelope.java:167 read, the framing"
          + " gate)";

  /** One mapping per corpus rule. */
  static List<RuleMapping> rules(EraContext ctx) {
    return rules(ctx, false);
  }

  /**
   * One mapping per corpus rule for the Pragma {@code cbor-decoding} report: identical to {@link
   * #rules(EraContext)}, with standalone {@code auxiliary_data} accepting the non-{@code Annotator}
   * {@code decodeRecordNamed} outer {@code 9f <metadata> <scripts> ff} framing that the reference
   * {@code DecCBOR (AlonzoTxAuxData ConwayEra)} instance accepts ({@code Alonzo/TxAuxData.hs:253}).
   */
  static List<RuleMapping> ndcRules(EraContext ctx) {
    return rules(ctx, true);
  }

  private static List<RuleMapping> rules(EraContext ctx, boolean ndcAuxRecord) {
    int pv = ctx.protocolMajor();
    List<RuleMapping> m = new ArrayList<>();
    m.add(ndcAuxRecord ? ndcAuxiliaryData(pv) : auxiliaryData(pv));
    m.add(block(pv));
    m.add(certificate(pv));
    m.add(costModels());
    m.add(credential(pv));
    m.add(datumOption(pv));
    m.add(drep(pv));
    m.add(govAction(pv));
    m.add(header());
    m.add(headerBody());
    m.add(nativeScript(pv));
    m.add(plutusData(pv));
    m.add(proposalProcedure(pv));
    m.add(protocolParamUpdate(pv));
    m.add(redeemer(pv));
    m.add(redeemers(pv));
    m.add(relay(pv));
    m.add(script(pv));
    m.add(transaction(pv));
    m.add(transactionBody(pv));
    m.add(transactionInput(pv));
    m.add(transactionOutput(pv));
    m.add(transactionWitnessSet(pv));
    m.add(value(pv));
    m.add(votingProcedure(pv));
    return m;
  }

  /** Decode {@code tx} through the wire entry point, after the single-item check on the sample. */
  private static DecodedTransaction wire(byte[] sample, byte[] tx, int pv) {
    requireSingleItem(sample);
    return ConwayTx.decodeTransaction(tx, pv);
  }

  /**
   * The re-encoding step of a ROUND_TRIP rule. The verdict (ACCEPT/REJECT) belongs to the wire
   * decoder that ran before it. When the encoder itself refuses a sample the decoder accepted, it
   * returns no bytes (the harness reports REENCODE_UNNORMALISABLE on a valid sample) instead of
   * throwing: a throw would count as a REJECT and hide that the decoder accepted a mutated sample.
   */
  private static byte[] encoded(java.util.function.Supplier<byte[]> encoder) {
    try {
      return encoder.get();
    } catch (CborException | IllegalStateException | IllegalArgumentException refusedByEncoder) {
      return new byte[0];
    }
  }

  /**
   * A body-embedded rule, ROUND_TRIP: the verdict is the wire decoder's (the single-item check on
   * the sample, then the transaction with the sample in the position {@code wrap} gives it), and
   * the re-encoding is {@code encode} applied to the typed object that same decode built (one
   * decode, not a second). {@code basis} names the production encoder and its upstream type for the
   * report. See {@link #encoded}.
   */
  private static RuleMapping inBodyTyped(
      String rule,
      String where,
      String basis,
      java.util.function.UnaryOperator<byte[]> wrap,
      int pv,
      Function<DecodedTransaction, byte[]> encode) {
    return RuleMapping.roundTrip(
        rule,
        TX_ENTRY + "; " + where,
        basis,
        input -> {
          DecodedTransaction t = wire(input, txWithBody(wrap.apply(input)), pv);
          return encoded(() -> encode.apply(t));
        },
        REJECTS);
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
   * {@code plutus_data}: ROUND_TRIP, bytes hashed (exact comparison, no normalisation). bean has no
   * Plutus {@code Data} type on the ledger side and so no encoder; what it keeps is the datum's
   * stored bytes, sliced from {@code TxPartGrammar.normalize(..)} output ({@code
   * ConwayTx.decodeWitnessSet}, :1608) as the raw item ({@code ConwayTx.java:1782-1783}, {@code
   * WitnessSet.plutusDatums}), and those stored bytes are what bean hashes. They are the
   * "re-encoding" compared with the reference, so a slicing or normalising fault shows as a
   * divergence. The decoder validates nothing of the item beyond its CBOR framing ({@code
   * PlutusDataValidator} is used only for flat {@code con data} constants, {@code
   * UplcFlatDecoder.java:579}). The entry point is the witness-set decoder the wire uses (key 4
   * {@code [* plutus_data]}); the sample is wrapped as {@code {4: [sample]}}.
   *
   * <p>Like the {@code value} mapping, the sample is first run through the production framing gate,
   * {@code TxPartGrammar.check(wrapped, WITNESS_SET, TxEnvelope.decoderVersionFor(protocol))},
   * because production never reaches {@code decodeWitnessSet} without it: the wire path reads the
   * witness set with {@code TxPartGrammar.readPart(.., WITNESS_SET, ..)} ({@code
   * TxEnvelope.java:184}) and the block path with {@code TxPartGrammar.items(.., WITNESS_SET, ..)}
   * ({@code ConwayBlockBody.java:398}). Calling the typed decoder alone skipped that gate and
   * accepted the 300 {@code invalid-zap-1..3} samples production refuses (owner approval
   * 2026-10-17; prototype measurement {@code b6e094cf1}).
   */
  private static RuleMapping plutusData(int protocolMajor) {
    return RuleMapping.roundTrip(
        "plutus_data",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayTx.java:1608"
            + " (decodeWitnessSet, case 4 at :1782)",
        input -> {
          byte[] wrapped = new byte[input.length + 3];
          wrapped[0] = (byte) 0xa1; // {
          wrapped[1] = 0x04; //   4:
          wrapped[2] = (byte) 0x81; //   [ one element
          System.arraycopy(input, 0, wrapped, 3, input.length);
          // The framing gate production runs on a witness set before the typed decoder (wire:
          // TxEnvelope.java:184; block: ConwayBlockBody.java:398), at the report's decoder version.
          TxPartGrammar.check(
              wrapped, TxPartGrammar.Part.WITNESS_SET, TxEnvelope.decoderVersionFor(protocolMajor));
          WitnessSet ws = ConwayTx.decodeWitnessSet(wrapped, protocolMajor);
          List<byte[]> datums = ws.plutusDatums();
          if (datums.size() != 1 || datums.get(0).length != input.length) {
            throw new IllegalStateException("bytes after the plutus_data item");
          }
          return datums.get(0);
        },
        REJECTS);
  }

  /**
   * {@code value}: ROUND_TRIP. bean decodes a {@code value} only inside a transaction output of a
   * body, so the sample is embedded in the smallest body, {@code {1: [[h'', value]]}}, and run the
   * way production sequences it:
   *
   * <ol>
   *   <li>the framing gate at the report's decoder version, {@code TxPartGrammar.check(body, BODY,
   *       TxEnvelope.decoderVersionFor(protocol))} (block path: {@code ConwayBlockBody.java:343}
   *       {@code TxPartGrammar.items(.., Part.BODY, decoderVersion)}; wire path: {@code
   *       ConwayTx.java:136} -> {@code TxEnvelope.java:181} {@code TxPartGrammar.readPart}). Below
   *       decoder version 12 it refuses the ordinary indefinite {@code [coin, multiasset]} record
   *       ({@code Excess terms in array}) that a bare TxOut decoder would accept;
   *   <li>{@code TxPartGrammar.normalize(body, BODY)}, the bytes every later decoder reads;
   *   <li>the TxOut decoder every block output goes through, {@code
   *       ConwayOutputCodec.decodeSizedOutput} ({@code ConwayOutputCodec.java:125}, value arm
   *       {@code decodeValue} at :346), on that normalized body.
   * </ol>
   *
   * Its re-encoding is {@link MaryValueEncoder}, bean's byte-identical encoder of the reference's
   * {@code EncCBOR MaryValue}.
   */
  private static RuleMapping value(int protocolMajor) {
    int decoderVersion = TxEnvelope.decoderVersionFor(protocolMajor);
    return RuleMapping.roundTrip(
        "value",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayOutputCodec.java:125"
            + " (decodeSizedOutput) behind the production gate"
            + " cbor/src/main/java/com/zw3rk/bean/cbor/TxPartGrammar.java:155 (check), as"
            + " ConwayBlockBody.java:343",
        input -> {
          byte[] body = new byte[input.length + 5];
          body[0] = (byte) 0xa1; // { one entry
          body[1] = 0x01; //   1: outputs
          body[2] = (byte) 0x81; //   [ one output
          body[3] = (byte) 0x82; //     [
          body[4] = 0x40; //       h'' (the address, not examined here)
          System.arraycopy(input, 0, body, 5, input.length);
          TxPartGrammar.check(body, TxPartGrammar.Part.BODY, decoderVersion);
          byte[] normalized = TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY);
          CborReader r = new CborReader(MemorySegment.ofArray(normalized));
          r.readMapHeader();
          r.readUInt();
          r.readArrayHeader();
          Transaction.Output out = ConwayOutputCodec.decodeSizedOutput(r, false, true);
          if (r.hasRemaining()) {
            throw new IllegalStateException("bytes after the value item");
          }
          return MaryValueEncoder.encode(out.value());
        },
        REJECTS);
  }

  /**
   * As {@link #inBody}, ROUND_TRIP: after the wire decoder accepts the sample, its re-encoding is
   * {@code StockCbor.reencode(shape, sample)} ({@code StockCbor.java:81}), bean's production
   * encoder of the stock node's {@code EncCBOR} for that type ({@code StockShapes}, the N2C reply
   * path). The encoder reads the sample bytes itself and is not the block-acceptance verdict, so
   * see {@link #encoded}: a refusal by the encoder never turns an accepted sample into a REJECT.
   */
  private static RuleMapping inBodyStock(
      String rule,
      String where,
      StockCbor.Shape shape,
      java.util.function.UnaryOperator<byte[]> wrap,
      int pv) {
    return RuleMapping.roundTrip(
        rule,
        TX_ENTRY + "; " + where,
        input -> {
          wire(input, txWithBody(wrap.apply(input)), pv);
          return encoded(() -> StockCbor.reencode(shape, input));
        },
        REJECTS);
  }

  /**
   * {@code auxiliary_data}: ROUND_TRIP, hashed (exact bytes). The sample is the last element of a
   * standalone transaction; {@code TxEnvelope.read} checks it with {@code TxAuxDataGrammar} at the
   * Conway decoder version and keeps its verbatim bytes ({@code rawAuxiliaryData}), which bean
   * hashes against the body's {@code auxiliary_data_hash}. Those stored bytes are the re-encoding.
   */
  private static RuleMapping auxiliaryData(int pv) {
    return RuleMapping.roundTrip(
        "auxiliary_data",
        TX_ENTRY + "; auxiliary_data is the 4th element",
        input -> {
          DecodedTransaction t = wire(input, tx(MIN_BODY, hex("a0"), input), pv);
          return t.rawAuxiliaryData();
        },
        REJECTS);
  }

  /**
   * Standalone {@code auxiliary_data} for the Pragma {@code cbor-decoding} report: the reference
   * corpus tests {@code DecCBOR (AlonzoTxAuxData ConwayEra)} (non-{@code Annotator}), which reads
   * the outer 2-element {@code [metadata, native_scripts]} record with {@code decodeRecordNamed}
   * ({@code Alonzo/TxAuxData.hs:253-257}), accepting {@code 9f <metadata> <scripts> ff}, while
   * keeping Conway version-9 {@code Annotator} rules on the nested {@code Timelock} native scripts.
   */
  private static RuleMapping ndcAuxiliaryData(int pv) {
    return RuleMapping.roundTrip(
        "auxiliary_data",
        TX_ENTRY + "; auxiliary_data is the 4th element (outer decodeRecordNamed)",
        input -> {
          requireSingleItem(input);
          byte[] envelopeAux = input;
          if (input.length >= 2 && (input[0] & 0xFF) == 0x9F && (input[1] & 0xFF) != 0xFF) {
            CborReader r = new CborReader(MemorySegment.ofArray(input));
            r.readArrayHeader();
            r.skipValue();
            r.skipValue();
            if (!r.tryReadBreak() || r.hasRemaining()) {
              throw new IllegalStateException("auxiliary_data record must have 2 elements");
            }
            envelopeAux = new byte[input.length - 1];
            envelopeAux[0] = (byte) 0x82;
            System.arraycopy(input, 1, envelopeAux, 1, input.length - 2);
          }
          wire(envelopeAux, tx(MIN_BODY, hex("a0"), envelopeAux), pv);
          return input;
        },
        REJECTS);
  }

  /**
   * {@code block}: ROUND_TRIP. The block the way {@code BlockFetch} delivers it, {@code [era,
   * block]}, split by {@code BlockView.decode} (header, then the four segments at the Conway
   * decoder version) and paired by {@code ConwayBlockBody.decode}, exactly the composition of
   * {@code consensus/.../ConwayShapedBody.of} (:66-84; the strict-wire gate it also calls is
   * default off). The re-encoding is {@code BlockView.blockBytes}: a definite array over the
   * retained header and segments, which upstream pre-encodes (cardano-ledger {@code a8202cd7f3}
   * {@code Alonzo/BlockBody/Internal.hs:82-89, 136-139}). No valid sample exists today, so no score
   * moves; the mapping is the harness a corpus with a valid block runs.
   */
  private static RuleMapping block(int pv) {
    int dv = TxEnvelope.decoderVersionFor(pv);
    return RuleMapping.roundTrip(
        "block",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/blockfetch/BlockView.java:195"
            + " (decode), then"
            + " ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/ConwayBlockBody.java:323"
            + " (decode), as consensus/.../runtime/ConwayShapedBody.java:66",
        "BlockView.blockBytes: [header, segments...] over the retained header and segments"
            + " (pre-encoded upstream, Alonzo/BlockBody/Internal.hs:82-89,136-139)",
        input -> {
          requireSingleItem(input);
          BlockView v = BlockView.decode(cat(hex("8207"), input));
          List<byte[]> segs = v.bodySegments();
          ConwayBlockBody.decode(segs.size() > 4 ? segs.subList(0, 4) : segs, false, dv);
          return encoded(v::blockBytes);
        },
        REJECTS);
  }

  /** {@code certificate}: the only element of the body's certificate set (key 4). */
  private static RuleMapping certificate(int pv) {
    return inBodyTyped(
        "certificate",
        "ConwayTx.java:822 (decodeCertificates) via body key 4",
        "ConwayEncoders.certificate: the typed Cert serialised field by field, anchors of tags 15,"
            + " 16 and 18 included (Conway/TxCert.hs:490-536,:646-673, not memoised)",
        in -> bodyWith(4, list1(in)),
        pv,
        t -> ConwayEncoders.certificate(only(t.body().certificates().certs(), "certificate")));
  }

  /**
   * {@code cost_models}: ROUND_TRIP through {@code CostModels.decode} and its production encoder
   * {@code encodeCbor}. This is NOT the wire entry point: a Conway transaction keeps cost_models
   * raw inside the protocol_param_update ({@code protocol_param_update} rule); {@code
   * CostModels.decode} is the typed reader of its production callers {@code
   * SnapshotLoader.java:271} and node-app {@code PreConwayPParamUpdate.java:187}. Through the wire
   * wrapper ({@code {18: sample}} in a parameter change) all 100 valid samples are also accepted
   * and {@code StockShapes.COST_MODELS} re-encodes all 100 equal to the reference, so the baseline
   * does not depend on this choice. The corpus has no rejected sample for this rule.
   */
  private static RuleMapping costModels() {
    return RuleMapping.roundTrip(
        "cost_models",
        "ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/CostModels.java:82 (decode),"
            + " encoder :148 (encodeCbor)",
        input -> {
          requireSingleItem(input);
          CborReader r = new CborReader(MemorySegment.ofArray(input));
          return CostModels.decode(r).encodeCbor();
        },
        REJECTS);
  }

  /** {@code credential}: the stake credential of a {@code stake_registration} certificate. */
  private static RuleMapping credential(int pv) {
    return inBodyStock(
        "credential",
        "ConwayCbor.java:143 (readCredential) via certificate tag 0; encoder StockShapes.java:67"
            + " (CREDENTIAL)",
        StockShapes.CREDENTIAL,
        in -> bodyWith(4, list1(cat(hex("8200"), in))),
        pv);
  }

  /** {@code datum_option}: key 2 of a map-form output. */
  private static RuleMapping datumOption(int pv) {
    return inBodyTyped(
        "datum_option",
        "ConwayOutputCodec.java:150 (decodeDatumOption) via output key 2",
        "ConwayEncoders.datumOption: [0,hash] or [1,#6.24(inline)]; the inline BinaryData bytes are"
            + " bean's retained slice (memoised upstream, Plutus/Data.hs:151-152)",
        in -> bodyWithOutput(cat(hex("a30040010002"), in)),
        pv,
        t -> ConwayEncoders.datumOption(only(t.body().outputs(), "output").datum()));
  }

  /** {@code drep}: the DRep of a {@code vote_deleg} certificate. */
  private static RuleMapping drep(int pv) {
    return inBodyTyped(
        "drep",
        "ConwayTx.java:1192 (readDRep) via certificate tag 9",
        "ConwayEncoders.drep: the typed Cert.DRep serialised field by field (DRep.hs:74-88, not"
            + " memoised)",
        in -> bodyWith(4, list1(cat(hex("830982"), hex("00581c"), zeros(28), in))),
        pv,
        t -> {
          Cert cert = only(t.body().certificates().certs(), "certificate");
          if (cert instanceof Cert.DelegStaking d
              && d.delegatee() instanceof Cert.Delegatee.Vote v) {
            return ConwayEncoders.drep(v.drep());
          }
          throw new IllegalStateException("the wrapper certificate is not a vote delegation");
        });
  }

  /** {@code gov_action}: the action of a proposal procedure (body key 20). */
  private static RuleMapping govAction(int pv) {
    return inBodyStock(
        "gov_action",
        "Governance.java:470 (decodeGovAction) via decodeProposalProcedure :417, body key 20, after"
            + " the body scan ConwayTx.java:793 (collectProposalScriptNeeds) that refuses an"
            + " out-of-range type first (:807);"
            + " encoder StockShapes.java:155 (GOV_ACTION)",
        StockShapes.GOV_ACTION,
        in -> bodyWith(20, list1(proposal(in))),
        pv);
  }

  /**
   * {@code header}: {@code BlockHeader.decodeConway}, the header decoder every followed block goes
   * through ({@code BlockView.decode}). ROUND_TRIP over the verbatim header bytes bean keeps and
   * hashes for the block id ({@code rawHeader}, {@code headerHash}). The consensus module's {@code
   * PraosHeader.decode} is a second decoder of the same bytes (one mapping per rule).
   */
  private static RuleMapping header() {
    return RuleMapping.roundTrip(
        "header",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/"
            + "BlockHeader.java:239 (decodeConway)",
        input -> {
          requireSingleItem(input);
          return BlockHeader.decodeConway(input).rawHeader();
        },
        REJECTS);
  }

  /**
   * {@code header_body}: ROUND_TRIP. The first element of a header whose KES signature is a filler,
   * read by {@code PraosHeaderCodec.read}, the typed reader {@code BlockHeader.decodeConway} wraps
   * (same verdict, same trailing-byte check). The re-encoding is {@code Header.canonicalBody}, the
   * definite 10-field writer upstream signs ({@code Praos/BlockHeader.hs:115-119,178-192}). No
   * valid sample exists today, so no score moves.
   */
  private static RuleMapping headerBody() {
    return RuleMapping.roundTrip(
        "header_body",
        "network-protocols/src/main/java/com/zw3rk/bean/network/protocols/chainsync/"
            + "BlockHeader.java:239 (decodeConway), header_body is element 0 of the header",
        "PraosHeaderCodec.Header.canonicalBody: the definite 10-field header body over the typed"
            + " fields (Praos/BlockHeader.hs:178-192, not memoised; the Header is)",
        input -> {
          requireSingleItem(input);
          CborReader r =
              new CborReader(MemorySegment.ofArray(cat(hex("82"), input, bstr(zeros(448)))));
          PraosHeaderCodec.Header h = PraosHeaderCodec.read(r, BlockHeader.CONWAY_ERA);
          if (r.hasRemaining()) {
            throw new CborException("trailing bytes after block header");
          }
          return encoded(h::canonicalBody);
        },
        REJECTS);
  }

  /**
   * {@code native_script}: ROUND_TRIP, hashed. Witness-set key 1; the typed {@code NativeScript} is
   * checked by {@code NativeScript.decode}, and the verbatim bytes ({@code rawScript}) are what the
   * script hash is computed over.
   */
  private static RuleMapping nativeScript(int pv) {
    return RuleMapping.roundTrip(
        "native_script",
        TX_ENTRY + "; ConwayTx.java:1734 decodeWitnessSet key 1 -> NativeScript.decode",
        input -> {
          DecodedTransaction t =
              wire(input, tx(MIN_BODY, cat(hex("a10181"), input), hex("f6")), pv);
          List<WitnessSet.NativeScriptWitness> scripts = t.witnessSet().nativeScripts();
          if (scripts.size() != 1) {
            throw new IllegalStateException("expected one native script, got " + scripts.size());
          }
          return scripts.get(0).rawScript();
        },
        REJECTS);
  }

  /** {@code proposal_procedure}: the only element of body key 20. */
  private static RuleMapping proposalProcedure(int pv) {
    return inBodyStock(
        "proposal_procedure",
        "Governance.java:417 (decodeProposalProcedure) via body key 20, after the body scan"
            + " ConwayTx.java:793 (collectProposalScriptNeeds); encoder"
            + " StockShapes.java:174 (PROPOSAL_PROCEDURE)",
        StockShapes.PROPOSAL_PROCEDURE,
        in -> bodyWith(20, list1(in)),
        pv);
  }

  /**
   * {@code protocol_param_update}: the update of a {@code parameter_change_action} (body key 20).
   * bean keeps the update as raw bytes in the proposal and the grammar walk types it on every wire
   * and block path ({@code PParamUpdateGrammar}, T2-I), so the wire path is the verdict; {@code
   * EnactedParamUpdate.decode} reads it with the same typed reader at enactment.
   */
  private static RuleMapping protocolParamUpdate(int pv) {
    return inBodyStock(
        "protocol_param_update",
        "Governance.java:470 (decodeGovAction case 0) via body key 20, typed by TxPartGrammar"
            + " (PParamUpdateGrammar); encoder StockShapes.java:142"
            + " (PPARAMS_UPDATE)",
        StockShapes.PPARAMS_UPDATE,
        in -> bodyWith(20, list1(proposal(cat(hex("8400f6"), in, hex("f6"))))),
        pv);
  }

  /** {@code redeemer}: one element of the list form of witness-set key 5. */
  private static RuleMapping redeemer(int pv) {
    return RuleMapping.roundTrip(
        "redeemer",
        TX_ENTRY + "; ConwayTx.java:1919 (decodeRedeemers, list form) via witness-set key 5",
        "ConwayEncoders.redeemer: the record built from the typed fields; plutus_data is bean's"
            + " retained item (Data is memoised upstream, Plutus/Data.hs:95)",
        input -> {
          DecodedTransaction t =
              wire(input, tx(MIN_BODY, cat(hex("a10581"), input), hex("f6")), pv);
          return encoded(
              () -> ConwayEncoders.redeemer(only(t.witnessSet().redeemers(), "redeemer")));
        },
        REJECTS);
  }

  /**
   * {@code redeemers}: ROUND_TRIP, hashed. Witness-set key 5; the bytes compared are those the
   * script-integrity hash is taken over, {@code ScriptIntegrity.witnessPieces} (:216), cut from the
   * witness set as it arrived.
   */
  private static RuleMapping redeemers(int pv) {
    return RuleMapping.roundTrip(
        "redeemers",
        TX_ENTRY
            + "; ConwayTx.java:1919 (decodeRedeemers) via witness-set key 5; bytes:"
            + " ScriptIntegrity.java:216 (witnessPieces)",
        input -> {
          DecodedTransaction t = wire(input, tx(MIN_BODY, cat(hex("a105"), input), hex("f6")), pv);
          return ScriptIntegrity.witnessPieces(t.rawWitnessSet())[0];
        },
        REJECTS);
  }

  /** {@code relay}: the only relay of a pool registration certificate (tag 3). */
  private static RuleMapping relay(int pv) {
    return inBodyStock(
        "relay",
        "ConwayTx.java:1236 (decodeRelay) via certificate tag 3 (the pool registration); encoder"
            + " StockShapes.java:275 (RELAY)",
        StockShapes.RELAY,
        in ->
            bodyWith(
                4,
                list1(
                    cat(
                        hex("8a03581c"),
                        zeros(28),
                        hex("5820"),
                        zeros(32),
                        hex("0000d81e820102"),
                        rewardAccount(),
                        hex("80"),
                        list1(in),
                        hex("f6")))),
        pv);
  }

  /** {@code script}: the reference script of an output (key 3), inside {@code #6.24(bytes)}. */
  private static RuleMapping script(int pv) {
    return inBodyTyped(
        "script",
        "ConwayOutputCodec.java:207 (decodeReferenceScript) via output key 3",
        "ConwayEncoders.referenceScript: [type, plutus bytes], or [0, native] from the typed"
            + " NativeScript tree (Alonzo/Scripts.hs:709-726; the Timelock is memoised upstream and"
            + " its retained rawScript is checked against the tree in tests)",
        in -> bodyWithOutput(cat(hex("a30040010003"), cborInCbor(in))),
        pv,
        t -> ConwayEncoders.referenceScript(only(t.body().outputs(), "output")));
  }

  /**
   * {@code transaction}: ROUND_TRIP. The standalone transaction the wire carries, re-encoded by
   * {@code ConwayTx.encodeTransaction}: {@code [body, witness_set, valid, aux / nil]} over the
   * retained parts ({@code Alonzo/Tx.hs:496-503}). No valid sample exists today, so no score moves.
   */
  private static RuleMapping transaction(int pv) {
    return RuleMapping.roundTrip(
        "transaction",
        TX_ENTRY,
        "ConwayTx.encodeTransaction (TxEnvelope.conway): a definite four-element array over the"
            + " retained body, witness set and auxiliary data (memoised parts,"
            + " Alonzo/Tx.hs:496-503)",
        input -> {
          DecodedTransaction t = wire(input, input, pv);
          return encoded(() -> ConwayTx.encodeTransaction(t));
        },
        REJECTS);
  }

  /** {@code transaction_body}: the first element of a transaction. */
  private static RuleMapping transactionBody(int pv) {
    return RuleMapping.roundTrip(
        "transaction_body",
        TX_ENTRY
            + "; ConwayTx.java:442 (decodeBody0); hashed: the stored rawBody is the transaction id"
            + " preimage (no valid sample exists today)",
        input -> wire(input, txWithBody(input), pv).rawBody(),
        REJECTS);
  }

  /** {@code transaction_input}: the only element of body key 0. */
  private static RuleMapping transactionInput(int pv) {
    return inBodyTyped(
        "transaction_input",
        "ConwayTx.java:1677 (decodeInputs) via body key 0",
        "ConwayEncoders.transactionInput: the typed Transaction.Input serialised field by field"
            + " (TxIn.hs:120-124, not memoised)",
        ConwayCborDatasetWrappers::bodyWithInput,
        pv,
        t -> ConwayEncoders.transactionInput(only(t.body().inputs(), "input")));
  }

  /**
   * {@code transaction_output}: ROUND_TRIP. The sample is the only output of a standalone
   * transaction; the verdict is the wire decoder's. Its re-encoding is {@code StockTxOut.encode},
   * bean's encoder of the reference's {@code EncCBOR BabbageTxOut}, applied to the output bytes
   * taken from the body as bean normalizes it. That encoder re-reads those bytes itself: what this
   * compares is its output with the reference, and the acceptance of the wire decoder.
   */
  private static RuleMapping transactionOutput(int pv) {
    return RuleMapping.roundTrip(
        "transaction_output",
        TX_ENTRY
            + "; ConwayOutputCodec.java:125 (decodeSizedOutput) via body key 1; encoder"
            + " StockTxOut.java:76 (encode)",
        input -> {
          DecodedTransaction t = wire(input, txWithBody(bodyWithOutput(input)), pv);
          CborReader r =
              new CborReader(
                  MemorySegment.ofArray(
                      TxPartGrammar.normalize(t.rawBody(), TxPartGrammar.Part.BODY)));
          r.readMapHeader();
          r.readUInt();
          r.readArrayHeader();
          r.readUInt();
          r.readArrayHeader();
          byte[] raw = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
          return encoded(() -> StockTxOut.encode(raw));
        },
        REJECTS);
  }

  /** {@code transaction_witness_set}: the second element of a transaction. */
  private static RuleMapping transactionWitnessSet(int pv) {
    return RuleMapping.roundTrip(
        "transaction_witness_set",
        TX_ENTRY
            + "; ConwayTx.java:1734 (decodeWitnessSet); hashed: the stored rawWitnessSet (no valid"
            + " sample exists today)",
        input -> wire(input, tx(MIN_BODY, input, hex("f6")), pv).rawWitnessSet(),
        REJECTS);
  }

  /** {@code voting_procedure}: the vote of one voter on one action (body key 19). */
  private static RuleMapping votingProcedure(int pv) {
    return inBodyTyped(
        "voting_procedure",
        "Governance.java:441 (decodeVotingProceduresWithAnchors) via body key 19",
        "ConwayEncoders.votingProcedure: the typed Vote and Anchor serialised field by field"
            + " (Procedures.hs:500-505, not memoised)",
        in -> bodyWith(19, cat(hex("a1"), keyVoter(), hex("a1"), govActionId(), in)),
        pv,
        t -> {
          Governance.TxGovernance gov = t.body().governance();
          Governance.Voter voter = onlyKey(gov.votes(), "voter");
          Map<Governance.GovActionId, Governance.Vote> votes = gov.votes().get(voter);
          Governance.GovActionId action = onlyKey(votes, "action");
          Cert.Anchor anchor =
              gov.voteAnchors().getOrDefault(voter, Map.of()).get(action); // null when nil
          return ConwayEncoders.votingProcedure(votes.get(action), anchor);
        });
  }

  /** A committee voter {@code [0, h28]}... role 0 is the constitutional committee key. */
  private static byte[] keyVoter() {
    return keyCredential();
  }

  /** A governance action id {@code [h32, 0]}. */
  private static byte[] govActionId() {
    return cat(hex("825820"), zeros(32), hex("00"));
  }
}
