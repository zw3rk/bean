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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression (L-SDH): {@code script_data_hash} (tx body key 11) was decoded and dropped. A Plutus
 * transaction with a wrong or absent hash passed bean's mempool and could be forged, while every
 * other node rejects it at UTXOW ({@code PPViewHashesDontMatch}, {@code
 * ScriptIntegrityHashMismatch} from protocol 11).
 *
 * <h2>What upstream computes</h2>
 *
 * cardano-ledger {@code a8202cd7f3}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:391-418} and {@code Rules/Utxow.hs:278-298}:
 *
 * <pre>{@code
 * originalBytes (ScriptIntegrity m d l) =
 *   originalBytes m <> (if null d then mempty else originalBytes d) <> serialize (encodeLangViews l)
 * mkScriptIntegrity pp tx langs
 *   | null redeemers, null langViews, null datums = SNothing
 *   | otherwise = SJust (ScriptIntegrity redeemers datums (Set.map (getLanguageView pp) langs))
 * }</pre>
 *
 * An absent redeemer field is {@code Redeemers mempty}, memoised at the era's lowest version: the
 * empty map {@code A0} from protocol 9, the empty list {@code 80} before ({@code
 * Alonzo/TxWits.hs:160-171}).
 *
 * <h2>Evidence</h2>
 *
 * {@code script-integrity/real-txs.tsv} holds 19 real transactions from mainnet, preprod and
 * preview (koios {@code tx_cbor}, the epoch's {@code cost_models}, and the language of every
 * executed script from the witness set or the spent/reference output). They cover protocol 8 to 11,
 * PlutusV1 (double-bagged view), V2, V3, V2+V3, reference scripts, datum-only transactions under
 * both empty-redeemer defaults, and transactions with no key 11. The same code matched all 3,450
 * decodable transactions of the wider sweep they were drawn from.
 */
final class Regression_l_sdh_script_data_hash {

  private static final HexFormat HEX = HexFormat.of();

  /** One line of {@code real-txs.tsv}: net, tx id, protocol major, tx CBOR, executed, refs, cms. */
  private record RealTx(
      String net,
      String id,
      int protocolMajor,
      byte[] cbor,
      Set<Language> languages,
      CostModels costModels) {

    ConwayTx.DecodedTransaction decoded() {
      return decodeAt(cbor, protocolMajor);
    }
  }

  /**
   * The transaction with its witness set read at its own protocol major. The envelope and the body
   * are read as {@link ConwayTx#decodeTransaction(byte[])} reads them. A Babbage witness set may
   * hold a field the Conway reader refuses: the protocol-8 preprod transaction {@code a4ad2ec0…} of
   * the fixture carries an empty Plutus V2 script list, legal below decoder version 9 ({@code
   * scriptDecoder}, {@code Alonzo/TxWits.hs:756-764} at {@code a8202cd7f3}) and refused from it
   * ({@code scriptDecoderV9}, {@code :744-754}).
   */
  private static ConwayTx.DecodedTransaction decodeAt(byte[] cbor, int protocolMajor) {
    TxEnvelope.Parts parts = TxEnvelope.read(cbor);
    return new ConwayTx.DecodedTransaction(
        ConwayTx.decodeBody(
            parts.body(), false, ConwayTx.BodyLevel.TOP_LEVEL, TxEnvelope.DIJKSTRA_DECODER_VERSION),
        ConwayTx.decodeWitnessSet(parts.witnessSet(), protocolMajor),
        parts.body(),
        parts.witnessSet(),
        parts.auxiliaryData(),
        parts.valid());
  }

  private static List<RealTx> realTxs() throws IOException {
    List<RealTx> out = new ArrayList<>();
    try (InputStream in =
        Regression_l_sdh_script_data_hash.class.getResourceAsStream(
            "/script-integrity/real-txs.tsv")) {
      assertNotNull(in, "fixture script-integrity/real-txs.tsv");
      for (String line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).split("\n")) {
        if (!line.isBlank()) {
          out.add(parse(line));
        }
      }
    }
    return out;
  }

  private static RealTx parse(String line) {
    String[] f = line.split("\t", -1);
    byte[] cbor = HEX.parseHex(f[3]);
    ConwayTx.DecodedTransaction d = decodeAt(cbor, Integer.parseInt(f[2]));
    Map<String, Language> supplied = new HashMap<>();
    for (List<WitnessSet.PlutusScript> scripts :
        List.of(
            d.witnessSet().plutusV1Scripts(),
            d.witnessSet().plutusV2Scripts(),
            d.witnessSet().plutusV3Scripts())) {
      for (WitnessSet.PlutusScript s : scripts) {
        supplied.put(HEX.formatHex(s.scriptHash()), s.language());
      }
    }
    if (!f[5].equals("-")) {
      for (String ref : f[5].split(",")) {
        String[] kv = ref.split(":");
        switch (kv[1]) {
          case "plutusV1" -> supplied.putIfAbsent(kv[0], Language.V1);
          case "plutusV2" -> supplied.putIfAbsent(kv[0], Language.V2);
          case "plutusV3" -> supplied.putIfAbsent(kv[0], Language.V3);
          default -> {} // a native reference script runs no Plutus
        }
      }
    }
    Set<Language> languages = EnumSet.noneOf(Language.class);
    if (!f[4].equals("-")) {
      for (String executed : f[4].split(",")) {
        Language l = supplied.get(executed);
        assertNotNull(l, "executed script " + executed + " of " + f[1] + " must resolve");
        languages.add(l);
      }
    }
    Map<Integer, long[]> models = new HashMap<>();
    for (String part : f[6].split(";")) {
      String[] kv = part.split("=");
      int id =
          switch (kv[0]) {
            case "V1" -> CostModels.PLUTUS_V1;
            case "V2" -> CostModels.PLUTUS_V2;
            default -> CostModels.PLUTUS_V3;
          };
      models.put(id, Arrays.stream(kv[1].split(",")).mapToLong(Long::parseLong).toArray());
    }
    return new RealTx(f[0], f[1], Integer.parseInt(f[2]), cbor, languages, new CostModels(models));
  }

  private static RealTx realTx(String id) throws IOException {
    return realTxs().stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow();
  }

  /** A mainnet protocol-11 transaction with supplemental datums and no redeemers. */
  private static final String DATUM_ONLY_PV11 =
      "492d8ea2b082a98f7868dc7238b7db967255dda4acd27ca9f07f3596562e9379";

  /** A preprod protocol-10 transaction with neither datums nor redeemers (and no key 11). */
  private static final String PLAIN_PV10 =
      "722b8cd0782ee44a62850f4b9ef24fa2bc03c6ff25e8dc3d8b9f222ead9562e2";

  /** A preprod protocol-11 transaction running one PlutusV2 script. */
  private static final String PLUTUS_V2_PV11 =
      "958388bf513ef0e92d18dfe32f4a458f9e12713297004031c5166d673bae9102";

  // ───────────────────────── (+) real chain transactions match ─────────────────────────

  @Test
  void everyRealTransactionHashesToItsDeclaredScriptDataHash() throws IOException {
    List<RealTx> txs = realTxs();
    assertEquals(19, txs.size());
    for (RealTx t : txs) {
      ConwayTx.DecodedTransaction d = t.decoded();
      byte[] declared = ConwayTx.scriptDataHash(d.rawBody());
      Optional<byte[]> computed =
          ScriptIntegrity.scriptDataHash(
              d.rawWitnessSet(), t.languages(), t.costModels(), t.protocolMajor());
      if (declared == null) {
        assertTrue(computed.isEmpty(), t.net() + " " + t.id() + ": SNothing expected");
      } else {
        assertArrayEquals(
            declared,
            computed.orElseThrow(),
            t.net() + " " + t.id() + " (pv " + t.protocolMajor() + ")");
      }
      assertTrue(
          LedgerValidator.scriptIntegrityMismatch(
                  d.rawBody(), d.rawWitnessSet(), t.languages(), t.costModels(), t.protocolMajor())
              .isEmpty(),
          "the UTXOW rule accepts " + t.id());
    }
  }

  @Test
  void theFixtureCoversTheShapesThatMatter() throws IOException {
    List<RealTx> txs = realTxs();
    assertTrue(txs.stream().anyMatch(t -> t.languages().contains(Language.V1)), "PlutusV1");
    assertTrue(
        txs.stream().anyMatch(t -> t.languages().equals(EnumSet.of(Language.V2, Language.V3))));
    assertTrue(txs.stream().anyMatch(t -> t.protocolMajor() < 9 && !t.languages().isEmpty()));
    for (boolean conway : List.of(true, false)) {
      assertTrue(
          txs.stream()
              .anyMatch(
                  t ->
                      (t.protocolMajor() >= 9) == conway
                          && t.languages().isEmpty()
                          && !t.decoded().witnessSet().plutusDatums().isEmpty()),
          "a datum-only transaction under the " + (conway ? "A0" : "80") + " redeemer default");
    }
  }

  // ───────────────────────── (−) the hash binds every piece ─────────────────────────

  @Test
  void aChangedCostModelParameterIsAMismatch() throws IOException {
    RealTx t = realTx(PLUTUS_V2_PV11);
    ConwayTx.DecodedTransaction d = t.decoded();
    long[] v2 = t.costModels().forLanguage(CostModels.PLUTUS_V2).orElseThrow();
    v2[0]++;
    Map<Integer, long[]> models = new HashMap<>(t.costModels().byLanguage());
    models.put(CostModels.PLUTUS_V2, v2);
    Optional<ConwayApplyTxErr.ScriptIntegrityHashMismatch> m =
        LedgerValidator.scriptIntegrityMismatch(
            d.rawBody(), d.rawWitnessSet(), t.languages(), new CostModels(models), 11);
    assertTrue(m.isPresent(), "one cost-model parameter changes the hash");
    assertArrayEquals(ConwayTx.scriptDataHash(d.rawBody()), m.get().provided());
  }

  /**
   * CN104: from enacted protocol major 11 the mismatch is {@code ScriptIntegrityHashMismatch} (UTXOW
   * Sum 18) carrying the computed integrity's original bytes (Alonzo {@code Utxow.hs:294-298});
   * below it, and through the 5-argument entry point, it is {@code PPViewHashesDontMatch} (Sum 13).
   * The verdict (a mismatch) is the same in both.
   */
  @Test
  void cn104TheMismatchWireFormFollowsTheEnactedMajor() throws IOException {
    RealTx t = realTx(PLUTUS_V2_PV11);
    ConwayTx.DecodedTransaction d = t.decoded();
    long[] v2 = t.costModels().forLanguage(CostModels.PLUTUS_V2).orElseThrow();
    v2[0]++;
    Map<Integer, long[]> models = new HashMap<>(t.costModels().byLanguage());
    models.put(CostModels.PLUTUS_V2, v2);
    CostModels changed = new CostModels(models);
    for (int enacted : new int[] {9, 10}) {
      ConwayApplyTxErr.ScriptIntegrityHashMismatch below =
          LedgerValidator.scriptIntegrityMismatch(
                  d.rawBody(), d.rawWitnessSet(), t.languages(), changed, 11, enacted)
              .orElseThrow();
      assertFalse(below.sum18(), "major " + enacted);
      assertTrue(below.expectedOriginalBytes() == null);
    }
    ConwayApplyTxErr.ScriptIntegrityHashMismatch from =
        LedgerValidator.scriptIntegrityMismatch(
                d.rawBody(), d.rawWitnessSet(), t.languages(), changed, 11, 11)
            .orElseThrow();
    assertTrue(from.sum18());
    byte[] preimage =
        ScriptIntegrity.scriptDataPreimage(d.rawWitnessSet(), t.languages(), changed, 11)
            .orElseThrow();
    assertArrayEquals(preimage, from.expectedOriginalBytes());
    assertArrayEquals(
        com.zw3rk.bean.crypto.Blake2b.hash256(preimage), from.computed(), "hash = H(originalBytes)");
    assertArrayEquals(ConwayTx.scriptDataHash(d.rawBody()), from.provided());
    // the 5-argument entry point keeps the Sum 13 form
    assertFalse(
        LedgerValidator.scriptIntegrityMismatch(
                d.rawBody(), d.rawWitnessSet(), t.languages(), changed, 11)
            .orElseThrow()
            .sum18());
    // and the Sum 18 form is on the wire and back
    byte[] wire = HardForkApplyTxErrCodec.encode(from);
    ConwayApplyTxErr.ScriptIntegrityHashMismatch back =
        (ConwayApplyTxErr.ScriptIntegrityHashMismatch)
            HardForkApplyTxErrCodec.decodeFirst(wire).orElseThrow();
    assertTrue(back.sum18());
    assertArrayEquals(preimage, back.expectedOriginalBytes());
  }

  @Test
  void theEmptyRedeemerDefaultIsVersionSpecific() throws IOException {
    // Under protocol 8 an absent redeemer field is the empty LIST; the protocol-11 chain used the
    // empty MAP. Only the A0 default reproduces the declared hash.
    RealTx t = realTx(DATUM_ONLY_PV11);
    ConwayTx.DecodedTransaction d = t.decoded();
    assertTrue(d.witnessSet().redeemers().isEmpty());
    assertFalse(d.witnessSet().plutusDatums().isEmpty());
    byte[] declared = ConwayTx.scriptDataHash(d.rawBody());
    byte[] asBabbage =
        ScriptIntegrity.scriptDataHash(d.rawWitnessSet(), Set.of(), CostModels.EMPTY, 8)
            .orElseThrow();
    assertFalse(Arrays.equals(declared, asBabbage));
  }

  // ───────────────────────── mempool: enforced ─────────────────────────

  private static Mempool.Result admitWithKey11(RealTx t, byte[] key11) {
    ConwayTx.DecodedTransaction d = t.decoded();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(withKey11(d.rawBody(), key11))
            .writeEncoded(d.rawWitnessSet())
            .writeBool(d.valid())
            .writeEncoded(
                d.rawAuxiliaryData() == null ? new byte[] {(byte) 0xF6} : d.rawAuxiliaryData())
            .toByteArray();
    return Mempool.witnessesValid(1 << 20).admit(tx);
  }

  @Test
  void theMempoolRejectsAWrongScriptDataHash() throws IOException {
    RealTx t = realTx(DATUM_ONLY_PV11);
    byte[] declared = ConwayTx.scriptDataHash(t.decoded().rawBody());
    byte[] wrong = new byte[32];
    Mempool.Rejected r = assertInstanceOf(Mempool.Rejected.class, admitWithKey11(t, wrong));
    ConwayApplyTxErr.ScriptIntegrityHashMismatch m =
        assertInstanceOf(
            ConwayApplyTxErr.ScriptIntegrityHashMismatch.class, r.structured().orElseThrow());
    assertArrayEquals(wrong, m.provided());
    assertArrayEquals(declared, m.computed());
  }

  @Test
  void theMempoolRejectsAnAbsentScriptDataHashWhenDatumsNeedOne() throws IOException {
    RealTx t = realTx(DATUM_ONLY_PV11);
    Mempool.Rejected r = assertInstanceOf(Mempool.Rejected.class, admitWithKey11(t, null));
    ConwayApplyTxErr.ScriptIntegrityHashMismatch m =
        assertInstanceOf(
            ConwayApplyTxErr.ScriptIntegrityHashMismatch.class, r.structured().orElseThrow());
    assertNull(m.provided());
    assertNotNull(m.computed());
  }

  @Test
  void theMempoolRejectsAScriptDataHashWithNothingToBind() throws IOException {
    RealTx t = realTx(PLAIN_PV10);
    Mempool.Rejected r = assertInstanceOf(Mempool.Rejected.class, admitWithKey11(t, new byte[32]));
    ConwayApplyTxErr.ScriptIntegrityHashMismatch m =
        assertInstanceOf(
            ConwayApplyTxErr.ScriptIntegrityHashMismatch.class, r.structured().orElseThrow());
    assertNull(m.computed(), "no redeemers, datums or languages: upstream computes SNothing");
  }

  @Test
  void theMempoolAdmitsTheRealTransactions() throws IOException {
    for (String id : List.of(DATUM_ONLY_PV11, PLAIN_PV10)) {
      RealTx t = realTx(id);
      Mempool.Result r = Mempool.witnessesValid(1 << 20).admit(t.cbor());
      assertInstanceOf(Mempool.Accepted.class, r, id + ": " + r);
    }
  }

  // ───────────────────────── block path: counted, enforced on opt-in ─────────────────────────

  private static final byte[] SPEND_INPUT_ID = filled(32, 0x01);
  private static final byte[] COLLATERAL_INPUT_ID = filled(32, 0x02);

  /** One supplemental datum: the integer 42. */
  private static final byte[] DATUMS =
      new CborWriter().writeTag(258).writeArrayHeader(1).writeUInt(42).toByteArray();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The hash upstream computes for {@link #DATUMS} with no redeemers and no languages. */
  private static byte[] expectedDatumOnlyHash(int protocolMajor) {
    byte[] emptyRedeemers = {(byte) (protocolMajor >= 9 ? 0xA0 : 0x80)};
    byte[] noViews = {(byte) 0xA0};
    byte[] preimage = new byte[emptyRedeemers.length + DATUMS.length + noViews.length];
    System.arraycopy(emptyRedeemers, 0, preimage, 0, 1);
    System.arraycopy(DATUMS, 0, preimage, 1, DATUMS.length);
    preimage[preimage.length - 1] = (byte) 0xA0;
    return Blake2b.hash256(preimage);
  }

  /** A chain-invalid transaction carrying {@link #DATUMS} and the given key 11. */
  private static ConwayBlockBody.BlockTransaction blockTx(byte[] key11) {
    CborWriter w = new CborWriter().writeMapHeader(key11 == null ? 4 : 5);
    w.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(SPEND_INPUT_ID).writeUInt(0);
    w.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
        .writeUInt(900_000);
    w.writeUInt(2).writeUInt(100_000);
    if (key11 != null) {
      w.writeUInt(11).writeBytes(key11);
    }
    w.writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_INPUT_ID)
        .writeUInt(0);
    byte[] body = w.toByteArray();
    byte[] wits =
        new CborWriter().writeMapHeader(1).writeUInt(4).writeEncoded(DATUMS).toByteArray();
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeEncoded(wits).toByteArray(),
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray()); // tx 0 invalid
    return ConwayBlockBody.decode(segments).transactions().get(0);
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(SPEND_INPUT_ID, 0), UtxoEntry.ofCoin(1_000_000));
    utxo.put(new Transaction.Input(COLLATERAL_INPUT_ID, 0), UtxoEntry.ofCoin(5_000_000));
    return new LedgerValidator(utxo);
  }

  @Test
  void theBlockPathAppliesTheCorrectHashWithoutComment() {
    LedgerValidator v = validator();
    v.setScriptIntegrityEnforce(true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(expectedDatumOnlyHash(11))));
    assertEquals(0, v.scriptIntegrityDivergenceCount());
  }

  @Test
  void theBlockPathCountsAMismatchByDefault() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): scriptIntegrity.blockEnforce (L-SDH) now
    // enforces by default; this test's own intent is the count-only path (the method name predates
    // that flip), so it selects that explicitly instead of relying on the old implicit default.
    LedgerValidator v = validator();
    v.setScriptIntegrityEnforce(false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(new byte[32])));
    assertEquals(1, v.scriptIntegrityDivergenceCount());
  }

  @Test
  void theBlockPathRejectsAMismatchWhenEnforced() {
    LedgerValidator v = validator();
    v.setScriptIntegrityEnforce(true);
    ValidationException e =
        assertThrows(ValidationException.class, () -> v.applyBlockTransaction(blockTx(null)));
    ConwayApplyTxErr.ScriptIntegrityHashMismatch m =
        assertInstanceOf(
            ConwayApplyTxErr.ScriptIntegrityHashMismatch.class, e.structuredError().orElseThrow());
    assertNull(m.provided());
    assertArrayEquals(expectedDatumOnlyHash(11), m.computed());
  }

  @Test
  void beforeConwayTheEmptyRedeemerDefaultIsTheEmptyList() {
    LedgerValidator v = validator();
    v.setScriptIntegrityEnforce(true);
    v.setProtocolMajor(8);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(expectedDatumOnlyHash(8))));
  }

  // ───────────────────────── helpers ─────────────────────────

  /** {@code body} with key 11 replaced by {@code key11}, or removed when it is {@code null}. */
  private static byte[] withKey11(byte[] body, byte[] key11) {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    long n = r.readMapHeader();
    List<long[]> keys = new ArrayList<>();
    List<byte[]> values = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      long key = r.readUInt();
      byte[] value = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
      if (key != 11) {
        keys.add(new long[] {key});
        values.add(value);
      }
    }
    if (key11 != null) {
      keys.add(new long[] {11});
      values.add(new CborWriter().writeBytes(key11).toByteArray());
    }
    CborWriter w = new CborWriter().writeMapHeader(keys.size());
    for (int i = 0; i < keys.size(); i++) {
      w.writeUInt(keys.get(i)[0]).writeEncoded(values.get(i));
    }
    return w.toByteArray();
  }
}
