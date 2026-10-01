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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * WS75 — every record cardano-ledger builds with {@code RecD} that a transaction can carry, read
 * the way the node reads it: below decoder version 12 the record header and its break come before
 * the fields ({@code 9f ff f1 … fk} valid, {@code 9f f1 … fk ff} refused — cardano-ledger {@code
 * a8202cd7f3} {@code Decoding/Coders.hs:482}, {@code Decoding/Decoder.hs:690-698}); from 12 the
 * reverse ({@code ifDecoderVersionAtLeast (natVersion @12)} at each site, unchanged at the Leios
 * pin {@code d93c6546}). The sites: {@code Mary/Value.hs:306-318} (an output value), {@code
 * Plutus/ExUnits.hs:208-244} (ex units, prices), {@code BaseTypes.hs:1003-1011} (anchor), {@code
 * Conway/Governance/Procedures.hs:181-189, :487-497, :559-571, :1036-1046} (governance action id,
 * voting procedure, proposal procedure, constitution), {@code Alonzo/TxAuxData.hs:245-252} (the
 * list form of auxiliary data).
 *
 * <p>One transaction carries every one of them. Built with each record header-first it is valid in
 * a Conway block (decoder version 9), and bean must adopt the block and fold the transaction
 * exactly as it folds its definite twin; built with any one record in the ordinary indefinite form
 * the block is invalid, and bean must refuse it. A Dijkstra (version 12) block is the mirror image.
 */
final class Regression_ws75_recd_records_read_as_upstream {

  private static final HexFormat HEX = HexFormat.of();

  /** Every record position the transaction below carries. */
  enum Position {
    OUTPUT_VALUE,
    MAP_OUTPUT_VALUE,
    COLLATERAL_RETURN_VALUE,
    DREP_REGISTRATION_ANCHOR,
    DREP_UPDATE_ANCHOR,
    COMMITTEE_RESIGNATION_ANCHOR,
    VOTE_GOV_ACTION_ID,
    VOTING_PROCEDURE,
    VOTE_ANCHOR,
    CONSTITUTION_PROPOSAL,
    CONSTITUTION_PROPOSAL_ANCHOR,
    PREVIOUS_GOV_ACTION_ID,
    CONSTITUTION,
    CONSTITUTION_ANCHOR,
    PARAMETER_CHANGE_PROPOSAL,
    PRICES,
    MAX_TX_EX_UNITS,
    MAX_BLOCK_EX_UNITS,
    REDEEMER_EX_UNITS,
    AUXILIARY_DATA_LIST
  }

  enum Framing {
    DEFINITE,
    HEADER_FIRST,
    ORDINARY
  }

  private static String rec(Framing f, String... fields) {
    String body = String.join("", fields);
    return switch (f) {
      case DEFINITE -> String.format("%02x", 0x80 + fields.length) + body;
      case HEADER_FIRST -> "9fff" + body;
      case ORDINARY -> "9f" + body + "ff";
    };
  }

  private static String rep(String hex, int n) {
    return hex.repeat(n);
  }

  private static byte[] bytes(int b, int n) {
    byte[] out = new byte[n];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  private static final byte[] PAYMENT_SECRET = bytes(5, Ed25519.SECRET_KEY_SIZE);
  private static final byte[] PAYMENT_VKEY = Ed25519.derivePublicKey(PAYMENT_SECRET);
  private static final String ADDR =
      "581d60" + HEX.formatHex(Blake2b.hash224(PAYMENT_VKEY)); // enterprise key address, testnet
  private static final String MA = "a1581c" + rep("aa", 28) + "a1446265616e1903e8";
  private static final String URL = "6668747470733a"; // "https:"
  private static final String H32 = "5820" + rep("22", 32);
  private static final String CRED = "8200581c" + rep("33", 28);
  private static final String ACCOUNT = "581de0" + rep("44", 28);
  private static final String VOTER = "8202581c" + rep("55", 28); // [2, drep keyhash]
  private static final String PRICE = "d81e820103"; // 1/3
  private static final String METADATA =
      "a11902a2a1636d7367816477733735"; // {674: {"msg": ["ws75"]}}

  /** A transaction's three parts. */
  record Tx(byte[] body, byte[] witnessSet, byte[] aux) {
    byte[] conwayEnvelope() {
      return new CborWriter()
          .writeArrayHeader(4)
          .writeEncoded(body)
          .writeEncoded(witnessSet)
          .writeBool(true)
          .writeEncoded(aux)
          .toByteArray();
    }
  }

  /** The transaction with each record framed by {@code framing}. */
  static Tx tx(Function<Position, Framing> framing) {
    String anchor = rec(framing.apply(Position.DREP_REGISTRATION_ANCHOR), URL, H32);
    String updateAnchor = rec(framing.apply(Position.DREP_UPDATE_ANCHOR), URL, H32);
    String resignAnchor = rec(framing.apply(Position.COMMITTEE_RESIGNATION_ANCHOR), URL, H32);
    String certs =
        "83"
            + "8410"
            + CRED
            + "1a001e8480"
            + anchor // [16, drep, deposit, anchor]
            + "8312"
            + CRED
            + updateAnchor // [18, drep, anchor]
            + "830f"
            + CRED
            + resignAnchor; // [15, cold, anchor]
    String gaid = rec(framing.apply(Position.VOTE_GOV_ACTION_ID), H32, "01");
    String votingProcedure =
        rec(
            framing.apply(Position.VOTING_PROCEDURE),
            "01",
            rec(framing.apply(Position.VOTE_ANCHOR), URL, H32));
    String votes = "a1" + VOTER + "a1" + gaid + votingProcedure;
    String constitution =
        rec(
            framing.apply(Position.CONSTITUTION),
            rec(framing.apply(Position.CONSTITUTION_ANCHOR), URL, H32),
            "f6");
    String newConstitution =
        "8305" + rec(framing.apply(Position.PREVIOUS_GOV_ACTION_ID), H32, "00") + constitution;
    String parameterChange =
        "8400f6"
            + "a3"
            + "13"
            + rec(framing.apply(Position.PRICES), PRICE, PRICE)
            + "14"
            + rec(framing.apply(Position.MAX_TX_EX_UNITS), "1a00989680", "1b00000002540be400")
            + "15"
            + rec(framing.apply(Position.MAX_BLOCK_EX_UNITS), "1a03b20b80", "1b0000001d1a94a200")
            + "f6";
    String proposals =
        "82"
            + rec(
                framing.apply(Position.CONSTITUTION_PROPOSAL),
                "1b00000017487ab000",
                ACCOUNT,
                newConstitution,
                rec(framing.apply(Position.CONSTITUTION_PROPOSAL_ANCHOR), URL, H32))
            + rec(
                framing.apply(Position.PARAMETER_CHANGE_PROPOSAL),
                "1b00000017487ab000",
                ACCOUNT,
                parameterChange,
                rec(Framing.DEFINITE, URL, H32));
    String aux = rec(framing.apply(Position.AUXILIARY_DATA_LIST), METADATA, "80");
    byte[] auxBytes = HEX.parseHex(aux);
    String body =
        "a8"
            + "00"
            + "d9010281825820"
            + rep("77", 32)
            + "00" // inputs
            + "01"
            + "82"
            + "82"
            + ADDR
            + rec(framing.apply(Position.OUTPUT_VALUE), "1a001e8480", MA) // [addr, value]
            + "a2"
            + "00"
            + ADDR
            + "01"
            + rec(framing.apply(Position.MAP_OUTPUT_VALUE), "1a002dc6c0", MA) // {0: addr, 1: value}
            + "02"
            + "1a00030d40" // fee
            + "04"
            + certs
            + "07"
            + "5820"
            + HEX.formatHex(Blake2b.hash256(auxBytes)) // auxiliary_data_hash
            + "10"
            + "82"
            + ADDR
            + rec(framing.apply(Position.COLLATERAL_RETURN_VALUE), "1a000f4240", MA)
            + "13"
            + votes
            + "14"
            + proposals;
    byte[] bodyBytes = HEX.parseHex(body);
    byte[] txId = Blake2b.hash256(bodyBytes);
    String witnessSet =
        "a2"
            + "00"
            + "818258"
            + "20"
            + HEX.formatHex(PAYMENT_VKEY)
            + "5840"
            + HEX.formatHex(Ed25519.sign(PAYMENT_SECRET, txId))
            + "05"
            + "a1"
            + "820000"
            + "82"
            + "d87980"
            + rec(framing.apply(Position.REDEEMER_EX_UNITS), "1903e8", "1a000f4240");
    return new Tx(bodyBytes, HEX.parseHex(witnessSet), auxBytes);
  }

  static Tx everywhere(Framing f) {
    return tx(p -> f);
  }

  static Tx onlyAt(Position at, Framing f) {
    return tx(p -> p == at ? f : Framing.DEFINITE);
  }

  /** A Conway block carrying {@code tx} — header KES-signed, body hash over the verbatim parts. */
  static byte[] conwayBlock(Tx tx) {
    return Regression_ws75_recd_quirk_block_path.conwayBlock(
        new Regression_ws75_recd_quirk_block_path.SignedTx(tx.body(), tx.witnessSet(), tx.aux()));
  }

  private static Point pointOf(BlockView v) {
    return Point.at(v.header().slot(), v.header().headerHash());
  }

  // ---- value rendering: records compared by content, byte arrays by hex ---------------------

  /** Components that legitimately differ between a record and its definite twin. */
  private static final Set<String> FRAMING_DEPENDENT =
      Set.of(
          "Transaction.txId", // the hash of different body bytes
          "Output.serializedSize", // the original-bytes size (BabbageTxOut sizedSize)
          "Output.valueSize",
          "WitnessSet.vkeyWitnesses", // the signature covers the txid
          // the raw update map: read by every consumer, compared below through the decoder that
          // builds the guardrail script's view of it (ScriptDataBuilder.changedParameters)
          "ParameterChange.protocolParamUpdate");

  static String render(Object o) {
    StringBuilder out = new StringBuilder();
    render(o, out);
    return out.toString();
  }

  private static void render(Object o, StringBuilder out) {
    if (o == null) {
      out.append("null");
    } else if (o instanceof byte[] b) {
      out.append(HEX.formatHex(b));
    } else if (o instanceof Optional<?> opt) {
      out.append("Optional[");
      render(opt.orElse(null), out);
      out.append(']');
    } else if (o instanceof Map<?, ?> m) {
      TreeMap<String, String> sorted = new TreeMap<>();
      m.forEach((k, v) -> sorted.put(render(k), render(v)));
      out.append(sorted);
    } else if (o instanceof Collection<?> c) {
      out.append('[');
      for (Object e : c) {
        render(e, out);
        out.append(',');
      }
      out.append(']');
    } else if (o.getClass().isRecord()) {
      out.append(o.getClass().getSimpleName()).append('(');
      for (RecordComponent rc : o.getClass().getRecordComponents()) {
        if (FRAMING_DEPENDENT.contains(o.getClass().getSimpleName() + "." + rc.getName())) {
          continue;
        }
        out.append(rc.getName()).append('=');
        try {
          Method accessor = rc.getAccessor();
          accessor.setAccessible(true);
          render(accessor.invoke(o), out);
        } catch (ReflectiveOperationException e) {
          throw new IllegalStateException(e);
        }
        out.append(';');
      }
      out.append(')');
    } else {
      out.append(o);
    }
  }

  // ---- (+) a Conway block, every record header-first --------------------------------------

  @Test
  void aConwayBlockWithEveryRecordHeaderFirstIsAdoptedAndReadLikeItsDefiniteTwin() {
    Tx quirk = everywhere(Framing.HEADER_FIRST);
    Tx twin = everywhere(Framing.DEFINITE);
    byte[] raw = conwayBlock(quirk);

    BlockView view = BlockView.decode(raw);
    assertTrue(view.bodyHashMatches(view.header().bodyHash()), "committed body hash");
    assertDoesNotThrow(
        () -> NodeFollower.validateFetchedBlock(0L, raw, view.header(), pointOf(view), null));

    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decode(view.bodySegments()).transactions().get(0);
    assertTrue(bt.decoded(), String.valueOf(bt.decodeFailure()));
    assertArrayEquals(quirk.body(), bt.bodyBytes(), "the verbatim body");
    assertArrayEquals(quirk.witnessSet(), bt.witnessBytes(), "the verbatim witness set");
    assertArrayEquals(quirk.aux(), bt.auxBytes(), "the verbatim auxiliary data");
    assertArrayEquals(Blake2b.hash256(quirk.body()), bt.tx().txId(), "txid over verbatim bytes");
    assertEquals(
        1 + quirk.body().length + quirk.witnessSet().length + quirk.aux().length,
        bt.size(),
        "fee size over the verbatim parts");

    ConwayBlockBody.BlockTransaction twinBt =
        ConwayBlockBody.decode(
                Regression_ws75_recd_quirk_block_path.producerSegments(
                    new Regression_ws75_recd_quirk_block_path.SignedTx(
                        twin.body(), twin.witnessSet(), twin.aux())))
            .transactions()
            .get(0);
    assertEquals(render(twinBt.tx()), render(bt.tx()), "the body reads as its definite twin");
    assertEquals(
        render(twinBt.witnessSet()), render(bt.witnessSet()), "the witness set reads as its twin");
    // An output's size is its original bytes (sizedSize): one more per header-first record.
    for (int i = 0; i < 2; i++) {
      assertEquals(
          twinBt.tx().outputs().get(i).serializedSize() + 1,
          bt.tx().outputs().get(i).serializedSize(),
          "output " + i + " size");
    }
    assertDoesNotThrow(
        () -> LedgerValidator.requireAuxiliaryData(bt.bodyBytes(), bt.auxBytes(), 10));
  }

  @Test
  void theGovernanceAndCertificateFoldsReadTheHeaderFirstBodyLikeItsTwin() {
    byte[] quirk = everywhere(Framing.HEADER_FIRST).body();
    byte[] twin = everywhere(Framing.DEFINITE).body();
    assertEquals(render(Governance.fromTxBody(twin)), render(Governance.fromTxBody(quirk)));
    assertEquals(
        render(DelegationCerts.fromTxBody(twin)), render(DelegationCerts.fromTxBody(quirk)));
    assertEquals(
        render(StakeDelegationCerts.fromTxBody(twin)),
        render(StakeDelegationCerts.fromTxBody(quirk)));
    assertEquals(2, Governance.fromTxBody(quirk).proposals().size());
    assertArrayEquals(
        changedParameters(parameterChange(twin)), changedParameters(parameterChange(quirk)));
  }

  private static byte[] parameterChange(byte[] body) {
    return ((Governance.GovAction.ParameterChange)
            Governance.fromTxBody(body).proposals().get(1).action())
        .protocolParamUpdate();
  }

  /** {@code ScriptDataBuilder.changedParameters}: the update map as a guardrail script sees it. */
  private static byte[] changedParameters(byte[] rawUpdate) {
    try {
      Method m =
          Class.forName("com.zw3rk.bean.ledger.conway.ScriptDataBuilder")
              .getDeclaredMethod("changedParameters", byte[].class);
      m.setAccessible(true);
      return (byte[]) m.invoke(null, (Object) rawUpdate);
    } catch (InvocationTargetException e) {
      throw (RuntimeException) e.getCause();
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void theUtxoFoldSpendsAndCreatesWhatTheTwinDoes() {
    Tx quirk = everywhere(Framing.HEADER_FIRST);
    Map<UtxoKey, UtxoLookup> diff =
        UtxoBlockDiff.of(
            ConwayBlockBody.decode(BlockView.decode(conwayBlock(quirk)).bodySegments()));
    byte[] txId = Blake2b.hash256(quirk.body());
    assertInstanceOf(UtxoLookup.Present.class, diff.get(new UtxoKey(txId, 0)));
    assertInstanceOf(UtxoLookup.Present.class, diff.get(new UtxoKey(txId, 1)));
    assertInstanceOf(
        UtxoLookup.Tombstone.class, diff.get(new UtxoKey(bytes(0x77, 32), 0)), "input spent");

    Tx twin = everywhere(Framing.DEFINITE);
    Map<UtxoKey, UtxoLookup> twinDiff =
        UtxoBlockDiff.of(
            ConwayBlockBody.decode(BlockView.decode(conwayBlock(twin)).bodySegments()));
    byte[] twinId = Blake2b.hash256(twin.body());
    for (int i = 0; i < 2; i++) {
      byte[] out = ((UtxoLookup.Present) diff.get(new UtxoKey(txId, i))).value();
      byte[] twinOut = ((UtxoLookup.Present) twinDiff.get(new UtxoKey(twinId, i))).value();
      assertEquals(
          render(ConwayTx.decodeTxOutEntry(twinOut)),
          render(ConwayTx.decodeTxOutEntry(out)),
          "stored output " + i);
    }
  }

  // ---- (+/−) one record at a time ---------------------------------------------------------

  @ParameterizedTest(name = "{0}")
  @EnumSource(Position.class)
  void aConwayBlockAdoptsTheHeaderFirstForm(Position at) {
    byte[] headerFirst = conwayBlock(onlyAt(at, Framing.HEADER_FIRST));
    BlockView view = BlockView.decode(headerFirst);
    assertDoesNotThrow(
        () ->
            NodeFollower.validateFetchedBlock(0L, headerFirst, view.header(), pointOf(view), null));
    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decode(view.bodySegments()).transactions().get(0);
    assertTrue(bt.decoded(), at + ": " + bt.decodeFailure());
    ConwayBlockBody.BlockTransaction twin =
        ConwayBlockBody.decode(
                BlockView.decode(conwayBlock(everywhere(Framing.DEFINITE))).bodySegments())
            .transactions()
            .get(0);
    assertEquals(render(twin.tx()), render(bt.tx()), at + ": reads as its definite twin");
    assertEquals(render(twin.witnessSet()), render(bt.witnessSet()), at + ": witness set");
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Position.class)
  void aConwayBlockRefusesTheOrdinaryIndefiniteForm(Position at) {
    byte[] ordinary = conwayBlock(onlyAt(at, Framing.ORDINARY));
    assertThrows(
        RuntimeException.class,
        () -> {
          BlockView v = BlockView.decode(ordinary);
          NodeFollower.validateFetchedBlock(0L, ordinary, v.header(), pointOf(v), null);
          ConwayBlockBody.BlockTransaction t =
              ConwayBlockBody.decode(v.bodySegments()).transactions().get(0);
          if (!t.decoded()) {
            throw t.decodeFailure();
          }
          LedgerValidator.requireAuxiliaryData(t.bodyBytes(), t.auxBytes(), 10);
        },
        at + ": the ordinary indefinite form is refused at decoder version 9");
  }

  // ---- Dijkstra (version 12): the mirror image --------------------------------------------

  private static byte[] dijkstraBody(Tx tx) {
    return NonSegregatedBlockBody.assemble(
        Optional.empty(),
        List.of(NonSegregatedBlockBody.transaction(tx.body(), tx.witnessSet(), tx.aux())),
        Optional.empty(),
        Optional.empty());
  }

  @Test
  void aDijkstraBodyReadsEveryOrdinaryIndefiniteRecordLikeItsTwin() {
    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decodeNonSegregated(dijkstraBody(everywhere(Framing.ORDINARY)), 12)
            .transactions()
            .get(0);
    ConwayBlockBody.BlockTransaction twin =
        ConwayBlockBody.decodeNonSegregated(dijkstraBody(everywhere(Framing.DEFINITE)), 12)
            .transactions()
            .get(0);
    assertTrue(bt.decoded(), String.valueOf(bt.decodeFailure()));
    assertEquals(render(twin.tx()), render(bt.tx()));
    assertEquals(render(twin.witnessSet()), render(bt.witnessSet()));
    assertArrayEquals(everywhere(Framing.ORDINARY).aux(), bt.auxBytes());
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Position.class)
  void aDijkstraBodyReadsTheOrdinaryIndefiniteForm(Position at) {
    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decodeNonSegregated(dijkstraBody(onlyAt(at, Framing.ORDINARY)), 12)
            .transactions()
            .get(0);
    ConwayBlockBody.BlockTransaction twin =
        ConwayBlockBody.decodeNonSegregated(dijkstraBody(everywhere(Framing.DEFINITE)), 12)
            .transactions()
            .get(0);
    assertTrue(bt.decoded(), at + ": " + bt.decodeFailure());
    assertEquals(render(twin.tx()), render(bt.tx()), at.name());
    assertEquals(render(twin.witnessSet()), render(bt.witnessSet()), at.name());
    assertDoesNotThrow(
        () -> LedgerValidator.requireAuxiliaryData(bt.bodyBytes(), bt.auxBytes(), 12));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Position.class)
  void aDijkstraBodyRefusesTheHeaderFirstForm(Position at) {
    byte[] body = dijkstraBody(onlyAt(at, Framing.HEADER_FIRST));
    assertThrows(
        RuntimeException.class,
        () -> {
          ConwayBlockBody.BlockTransaction t =
              ConwayBlockBody.decodeNonSegregated(body, 12).transactions().get(0);
          if (!t.decoded()) {
            throw t.decodeFailure();
          }
          LedgerValidator.requireAuxiliaryData(t.bodyBytes(), t.auxBytes(), 12);
        },
        at + ": version 12 reads the fields inside the record");
  }

  // ---- ImmutableDB chunks: one block after another ----------------------------------------

  @Test
  void aChunkFramesEachBlockWhereTheNodeEndsIt() {
    byte[] quirky = conwayBlock(everywhere(Framing.HEADER_FIRST));
    byte[] plain = conwayBlock(everywhere(Framing.DEFINITE));
    byte[] chunk = new byte[quirky.length + plain.length];
    System.arraycopy(quirky, 0, chunk, 0, quirky.length);
    System.arraycopy(plain, 0, chunk, quirky.length, plain.length);

    List<ImmutableChunk.Block> blocks = ImmutableChunk.blocks(chunk);
    assertEquals(2, blocks.size());
    assertArrayEquals(quirky, blocks.get(0).raw());
    assertArrayEquals(plain, blocks.get(1).raw());
  }
}
