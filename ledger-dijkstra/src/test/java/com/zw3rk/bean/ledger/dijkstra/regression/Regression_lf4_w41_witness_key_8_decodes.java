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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.utxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraWitnessSet;
import com.zw3rk.bean.ledger.dijkstra.SubTransaction;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7c: a transaction whose witness set carries key 8, {@code ? 8 :
 * nonempty_set<plutus_v4_script>}, decodes under rc-2026w41 at both levels and is deferred to
 * phase-2; before it key 8 stays an unknown key.
 *
 * <p>The rule, cardano-ledger {@code 505fa722}, {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:664}: {@code 8 -> Just $ decodeAccA acc
 * addScriptsTxWitsRaw (pure <$> alonzoPlutusScriptDecoder SPlutusV4)}, read by {@code
 * scriptDecoderV9} ({@code :759-769}: tag 258 optional, no duplicate, not empty); the CDDL agrees
 * ({@code dijkstra.cddl:871}). At the pin {@code a8202cd7f3} and at the Leios testnet's {@code
 * d93c6546} key 8 is {@code _ -> Nothing} ({@code TxWits.hs:641-650}, an unknown key, which {@code
 * decodeSparseKeyed} reports as a decoding failure), at the relays' {@code
 * cardano-ledger-conway-1.22.1.0} {@code txWitnessField n = invalidField n} ({@code :652}):
 * refused.
 *
 * <p>The single authoritative W42 witness-set decoder types key 8 alongside keys 0-7, so the typed
 * witness set is present and its bytes are kept. Since Plutus V4 step L6 (J4) the validator judges
 * the transaction: key 8's scripts are witness scripts like any other, so one that no level needs
 * is extraneous ({@code babbageMissingScripts}, {@code 505fa722} {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxow.hs:215-223}, over the scripts map key 8
 * joins, {@code Alonzo/TxWits.hs:664}). The generation is the one the transaction is decoded at
 * ({@code DijkstraTx.decodeTransaction(tx, prototype)}), at the top level and in every
 * sub-transaction.
 */
final class Regression_lf4_w41_witness_key_8_decodes {

  /** One 8-byte V4 script: the script of upstream's rc-2026w41 golden {@code tx.cbor}. */
  private static final byte[] V4_SCRIPT = HexFormat.of().parseHex("4701000022220011");

  /** {@code #6.258([h'…'])}. */
  private static byte[] scriptSet(byte[]... scripts) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(scripts.length);
    for (byte[] script : scripts) {
      w.writeBytes(script);
    }
    return w.toByteArray();
  }

  /** A signed single-level transaction whose witness set adds {@code 8: key8}. */
  private static byte[] withKey8(byte[] key8) {
    byte[] body = parentBody();
    return transaction(body, witnessSet(body, new Field(8, key8)), null);
  }

  /** A hierarchy whose one sub-transaction's witness set adds {@code 8: [V4_SCRIPT]}. */
  private static byte[] subWithKey8() {
    byte[] sub = subBody();
    byte[] subTx = transaction(sub, witnessSet(sub, new Field(8, scriptSet(V4_SCRIPT))), null);
    byte[] parent = parentBody(subTransactions(subTx));
    return transaction(parent, witnessSet(parent), null);
  }

  /** A hierarchy with no key 8 anywhere. */
  private static byte[] hierarchyWithoutKey8() {
    byte[] sub = subBody();
    byte[] subTx = transaction(sub, witnessSet(sub), null);
    byte[] parent = parentBody(subTransactions(subTx));
    return transaction(parent, witnessSet(parent), null);
  }

  /**
   * Decode {@code tx} at {@code prototype} and its sub-transactions too (the body decodes them on
   * demand, {@code subTransactionsDecoded()}).
   */
  private static void decodeBothLevels(byte[] tx, LeiosPrototype prototype) {
    DijkstraTx.decodeTransaction(tx, prototype).body().subTransactionsDecoded();
  }

  /** Whether the witness-set map {@code raw} has the key {@code wanted}. */
  private static boolean hasKey(byte[] raw, long wanted) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      if (r.readUInt() == wanted) {
        return true;
      }
      r.skipValue();
    }
    return false;
  }

  private static byte[] resource(String path) {
    try (var in = Regression_lf4_w41_witness_key_8_decodes.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** (+) W41: a top-level key 8 decodes; the witness set is typed and its bytes are kept. */
  @Test
  void w41DecodesKey8AndDefersIt() {
    byte[] body = parentBody();
    byte[] witnesses = witnessSet(body, new Field(8, scriptSet(V4_SCRIPT)));
    DijkstraTx.DecodedTransaction decoded =
        DijkstraTx.decodeTransaction(transaction(body, witnesses, null), LeiosPrototype.W42);
    assertTrue(decoded.witnessSet().isPresent(), "typed: the W42 decoder reads key 8");
    assertArrayEquals(witnesses, decoded.rawWitnessSet(), "the witness-set bytes are kept");
    assertEquals(
        DijkstraWitnessSet.Novelty.PLUTUS_V4_SCRIPTS,
        DijkstraWitnessSet.recognise(decoded.rawWitnessSet(), LeiosPrototype.W42));
    assertEquals(
        1, DijkstraWitnessSet.plutusV4Scripts(decoded.rawWitnessSet(), LeiosPrototype.W42).size());
  }

  /** (+) W41: a sub-transaction's key 8 decodes; both levels are typed. */
  @Test
  void w41DecodesKey8InASubTransaction() {
    DijkstraTx.DecodedTransaction decoded =
        DijkstraTx.decodeTransaction(subWithKey8(), LeiosPrototype.W42);
    assertTrue(decoded.witnessSet().isPresent(), "the parent has no key 8 and is typed");
    List<SubTransaction> subs = decoded.body().subTransactionsDecoded().orElseThrow();
    assertEquals(1, subs.size());
    assertTrue(subs.get(0).witnessSet().isPresent(), "the sub level is typed too");
    assertTrue(hasKey(subs.get(0).rawWitnessSet(), 8), "and keeps its key 8");
    assertEquals(
        DijkstraWitnessSet.Novelty.PLUTUS_V4_SCRIPTS,
        DijkstraWitnessSet.recognise(subs.get(0).rawWitnessSet(), LeiosPrototype.W42));
  }

  /** (+) W41: upstream's rc-2026w41 golden, key 8 at both levels, decodes. */
  @Test
  void w41DecodesTheUpstreamGolden() {
    DijkstraTx.DecodedTransaction decoded =
        DijkstraTx.decodeTransaction(resource("/golden/dijkstra-tx-w41.cbor"), LeiosPrototype.W42);
    assertTrue(decoded.witnessSet().isPresent(), "typed: a guarding redeemer and key 8");
    List<SubTransaction> subs = decoded.body().subTransactionsDecoded().orElseThrow();
    assertEquals(1, subs.size());
    assertTrue(subs.get(0).witnessSet().isPresent(), "the sub-transaction's too");
    for (byte[] witnesses : List.of(decoded.rawWitnessSet(), subs.get(0).rawWitnessSet())) {
      assertTrue(hasKey(witnesses, 8), "the golden carries key 8 at this level");
      // key 8 is typed by the W42 rule at both levels (the guarding redeemer is recognised first)
      assertDoesNotThrow(
          () -> DijkstraPhase2.Witnesses.of(witnesses, LeiosPrototype.W42),
          "the golden witness set is typed");
    }
  }

  /** (−) Below W42: key 8 is an unknown witness-set key at both levels, as at d93c6546. */
  @Test
  void beforeW41Key8IsAnUnknownKeyAtBothLevels() {
    for (LeiosPrototype before : List.of(LeiosPrototype.NONE)) {
      for (byte[] tx : List.of(withKey8(scriptSet(V4_SCRIPT)), subWithKey8())) {
        RuntimeException refused =
            assertThrows(RuntimeException.class, () -> decodeBothLevels(tx, before));
        assertTrue(
            refused.getMessage().contains("unknown witness_set key 8"),
            before + ": " + refused.getMessage());
      }
      assertEquals(
          DijkstraWitnessSet.Novelty.NONE,
          DijkstraWitnessSet.recognise(
              witnessSet(parentBody(), new Field(8, scriptSet(V4_SCRIPT))), before));
    }
  }

  /** (−) W41: an empty key 8 and a script held twice do not decode. */
  @Test
  void w41RefusesAnEmptyKey8AndAScriptTwice() {
    for (byte[] key8 : List.of(scriptSet(), scriptSet(V4_SCRIPT, V4_SCRIPT))) {
      byte[] tx = withKey8(key8);
      assertThrows(
          RuntimeException.class, () -> DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42));
    }
  }

  /**
   * (−) W41: the validator judges a key-8 transaction, at either level: the PlutusV4 script no
   * level needs is an extraneous witness script, not a deferral.
   */
  @Test
  void theValidatorJudgesKey8AtEitherLevel() {
    byte[] tx = withKey8(scriptSet(V4_SCRIPT));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(utxo())
                    .validate(DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42), -1L, true));
    assertExtraneousV4Script(refused);

    ValidationException subRefused =
        assertThrows(
            ValidationException.class,
            () ->
                validator(utxo())
                    .validate(
                        DijkstraTx.decodeTransaction(subWithKey8(), LeiosPrototype.W42),
                        -1L,
                        true));
    assertExtraneousV4Script(subRefused);
  }

  private static void assertExtraneousV4Script(ValidationException refused) {
    assertFalse(refused.getMessage().contains("deferred"), refused.getMessage());
    ConwayApplyTxErr.ExtraneousScripts extraneous =
        assertInstanceOf(
            ConwayApplyTxErr.ExtraneousScripts.class,
            refused.structuredError().orElse(null),
            refused.getMessage());
    assertEquals(
        HexFormat.of()
            .formatHex(
                new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V4, V4_SCRIPT)
                    .scriptHash()),
        HexFormat.of().formatHex(extraneous.scriptHashes().get(0)));
  }

  /**
   * (+) The valid neighbour: without key 8 a witness set types at every generation, W41 included,
   * at both levels, with the same bytes and the same novelty verdict.
   */
  @Test
  void withoutKey8EveryGenerationTypesTheWitnessSetAsBefore() {
    byte[] tx = hierarchyWithoutKey8();
    for (LeiosPrototype prototype : LeiosPrototype.values()) {
      DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx, prototype);
      assertTrue(decoded.witnessSet().isPresent(), prototype + ": the parent is typed");
      SubTransaction sub = decoded.body().subTransactionsDecoded().orElseThrow().get(0);
      assertTrue(sub.witnessSet().isPresent(), prototype + ": the sub level is typed");
      assertEquals(
          DijkstraWitnessSet.Novelty.NONE,
          DijkstraWitnessSet.recognise(decoded.rawWitnessSet(), prototype),
          prototype.toString());
    }
  }
}
