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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * N1 and the owner's ruling of 2026-10-13: <b>a transaction that fails to decode refuses the whole
 * block</b>, whatever the decoder threw.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}. A block body is decoded whole: {@code (bodies,
 * bodiesAnn) <- withSlice decCBOR}, {@code (wits, witsAnn) <- withSlice decCBOR} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:221-230}), so one transaction
 * body or witness set the decoder fails fails the block. A witness-set native script is the
 * record-sum {@code Summands "TimelockRaw"} ({@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:235-245}), whose definite header must
 * equal the record size ({@code decodeRecordSum}, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:660-664, :690-698}). A
 * Dijkstra block body decodes every transaction the same way ({@code decodeSeq
 * decodeDijkstraTopTxInBlock}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-201}). The tag the
 * relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule: {@code
 * Alonzo/BlockBody/Internal.hs:218-227}, {@code Allegra/Scripts.hs:211-221}, {@code
 * Decoding/Decoder.hs:635-639, :665-672}.
 *
 * <p>Before the fix {@code ConwayBlockBody} kept such a transaction as an inert placeholder and
 * adopted the block; only a {@link TxFieldRefused} refused it. Hand-built inputs.
 */
final class UndecodableTransactionRefusesTheBlockTest {

  /** {@code {1: [script]}}: a witness set holding one native script. */
  private static byte[] witnessSetWithScript(byte[] script) {
    return cat(hex("a10181"), script);
  }

  /** {@code [0, keyhash, 0]}: a pubkey script with one field too many. */
  private static final byte[] WRONG_COUNT_SCRIPT = cat(hex("8300"), h(28), hex("00"));

  /** {@code [0, keyhash]}. */
  private static final byte[] PUBKEY_SCRIPT = cat(hex("8200"), h(28));

  /** {@code {0: [], 1: [], 2: 0, 10: 0}}: body key 10 is not assigned. */
  private static final byte[] UNKNOWN_KEY_BODY = bodyWith(10, hex("00"));

  /** {@code {0: [], 1: [], 2: 0, 23: 0}}: a key only the Dijkstra era assigns. */
  private static final byte[] KEY_23_BODY = bodyWith(23, hex("00"));

  private static List<byte[]> segments(byte[]... bodiesThenWitnessSets) {
    int n = bodiesThenWitnessSets.length / 2;
    CborWriter bodies = new CborWriter().writeArrayHeader(n);
    CborWriter wits = new CborWriter().writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      bodies.writeEncoded(bodiesThenWitnessSets[i]);
      wits.writeEncoded(bodiesThenWitnessSets[n + i]);
    }
    return List.of(bodies.toByteArray(), wits.toByteArray(), hex("a0"), hex("80"));
  }

  /** A prototype-2026w35 non-segregated body of {@code [body, witness_set, nil]} transactions. */
  private static byte[] nonSegregated(byte[]... bodiesThenWitnessSets) {
    int n = bodiesThenWitnessSets.length / 2;
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().writeArrayHeader(n);
    for (int i = 0; i < n; i++) {
      w.writeArrayHeader(3)
          .writeEncoded(bodiesThenWitnessSets[i])
          .writeEncoded(bodiesThenWitnessSets[n + i])
          .writeNull();
    }
    return w.writeNull().writeNull().toByteArray();
  }

  /** A Dijkstra era judge that reads every transaction it is asked about, and records the asks. */
  private static final class Accepting implements TxLevelProjection {
    final List<byte[]> asked = new ArrayList<>();

    @Override
    public boolean isHierarchy(byte[] rawBody) {
      return false;
    }

    @Override
    public List<TxLevel> levelsOf(byte[] rawBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void requireEraDecodes(
        byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {
      asked.add(rawBody);
    }
  }

  /** A Dijkstra era judge that refuses every transaction with its own exception. */
  private static final class Refusing implements TxLevelProjection {
    final IllegalStateException refusal = new IllegalStateException("the era decoder refuses it");

    @Override
    public boolean isHierarchy(byte[] rawBody) {
      return true; // claiming the body does not make it decode
    }

    @Override
    public List<TxLevel> levelsOf(byte[] rawBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void requireEraDecodes(
        byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {
      throw refusal;
    }
  }

  // ---- (-) N1: a native script with the wrong field count in a witness set ---------------------

  @Test
  void aWrongCountNativeScriptInAWitnessSetRefusesAConwayBlock() {
    CborException refused =
        assertThrows(
            CborException.class,
            () ->
                ConwayBlockBody.decode(
                    segments(MIN_BODY, witnessSetWithScript(WRONG_COUNT_SCRIPT))));
    assertTrue(refused.getMessage().contains("record size mismatch"), refused.getMessage());
  }

  @Test
  void theRefusalDoesNotDependOnTheTransactionsPosition() {
    byte[] bad = witnessSetWithScript(WRONG_COUNT_SCRIPT);
    byte[] ok = witnessSetWithScript(PUBKEY_SCRIPT);
    assertThrows(
        CborException.class,
        () -> ConwayBlockBody.decode(segments(MIN_BODY, MIN_BODY, MIN_BODY, ok, ok, bad)));
    assertThrows(
        CborException.class,
        () -> ConwayBlockBody.decode(segments(MIN_BODY, MIN_BODY, MIN_BODY, bad, ok, ok)));
  }

  @Test
  void aNativeScriptKeyHashOfTheWrongCborTypeRefusesTheBlock() {
    // [0, "aaaa…"]: a text string where the key hash belongs (not a TxFieldRefused).
    byte[] textKeyHash = cat(hex("8200"), TailFieldFixtures.text(28));
    RuntimeException refused =
        assertThrows(
            RuntimeException.class,
            () -> ConwayBlockBody.decode(segments(MIN_BODY, witnessSetWithScript(textKeyHash))));
    assertFalse(refused instanceof TxFieldRefused, "a type error, not a bounded-field refusal");
  }

  // ---- (-) every other decode failure, both parts ----------------------------------------------

  @Test
  void anUnknownBodyKeyRefusesAConwayBlock() {
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> ConwayBlockBody.decode(segments(UNKNOWN_KEY_BODY, hex("a0"))));
    assertTrue(refused.getMessage().contains("key 10"), refused.getMessage());
    assertThrows(
        IllegalStateException.class,
        () -> ConwayBlockBody.decode(segments(UNKNOWN_KEY_BODY, hex("a0")), true),
        "the pre-Conway eras decode the body whole too");
  }

  @Test
  void anUnknownWitnessSetKeyRefusesAConwayBlock() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayBlockBody.decode(segments(MIN_BODY, hex("a10980"))));
  }

  /** In a Conway block the Conway decoder is the era's decoder: no other judge is asked. */
  @Test
  void aConwayBlockNeverAsksTheDijkstraJudge() {
    Accepting judge = new Accepting();
    for (byte[] body : new byte[][] {KEY_23_BODY, UNKNOWN_KEY_BODY}) {
      assertThrows(
          IllegalStateException.class,
          () ->
              ConwayBlockBody.decode(
                  segments(body, hex("a0")), false, ConwayBlockBody.CONWAY_DECODER_VERSION, judge));
    }
    assertThrows(
        CborException.class,
        () ->
            ConwayBlockBody.decode(
                segments(MIN_BODY, witnessSetWithScript(WRONG_COUNT_SCRIPT)),
                false,
                ConwayBlockBody.CONWAY_DECODER_VERSION,
                judge));
    assertTrue(judge.asked.isEmpty(), "the Dijkstra judge has no say in a Conway block");
  }

  // ---- a Dijkstra block: the era decoder decides ------------------------------------------------

  @Test
  void aDijkstraBlockIsRefusedWhenNoDijkstraDecoderReadsTheTransaction() {
    // TxLevelProjection.CONWAY: a process with no Dijkstra decoder. The Conway refusal stands.
    byte[] bad = witnessSetWithScript(WRONG_COUNT_SCRIPT);
    assertThrows(
        CborException.class,
        () ->
            ConwayBlockBody.decodeNonSegregated(
                nonSegregated(MIN_BODY, bad), 12, TxLevelProjection.CONWAY));
    IllegalStateException key23 =
        assertThrows(
            IllegalStateException.class,
            () ->
                ConwayBlockBody.decodeNonSegregated(
                    nonSegregated(KEY_23_BODY, hex("a0")), 12, TxLevelProjection.CONWAY));
    assertTrue(key23.getMessage().contains("key 23"), key23.getMessage());
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayBlockBody.decode(
                segments(KEY_23_BODY, hex("a0")), false, 12, TxLevelProjection.CONWAY),
        "the legacy segregated Dijkstra ranking block takes the same rule");
  }

  @Test
  void aDijkstraBlockIsRefusedWithTheEraDecodersOwnRefusal() {
    Refusing judge = new Refusing();
    assertSame(
        judge.refusal,
        assertThrows(
            IllegalStateException.class,
            () ->
                ConwayBlockBody.decodeNonSegregated(
                    nonSegregated(KEY_23_BODY, hex("a0")), 12, judge)));
    assertSame(
        judge.refusal,
        assertThrows(
            IllegalStateException.class,
            () -> ConwayBlockBody.decode(segments(KEY_23_BODY, hex("a0")), false, 12, judge)));
  }

  /** (+) What the era decoder reads stays in the block, in place, as raw parts. */
  @Test
  void aTransactionTheDijkstraDecoderReadsIsKeptInPlaceAsRawParts() {
    Accepting judge = new Accepting();
    byte[] wits = hex("a0");
    ConwayBlockBody body =
        ConwayBlockBody.decodeNonSegregated(
            nonSegregated(MIN_BODY, KEY_23_BODY, MIN_BODY, wits, wits, wits), 12, judge);

    assertEquals(3, body.transactions().size());
    assertTrue(body.transactions().get(0).decoded());
    assertTrue(body.transactions().get(2).decoded());
    ConwayBlockBody.BlockTransaction kept = body.transactions().get(1);
    assertFalse(kept.decoded(), "the Conway-shaped record cannot hold it");
    assertArrayEquals(KEY_23_BODY, kept.bodyBytes());
    assertArrayEquals(ConwayTx.txId(KEY_23_BODY), kept.tx().txId());
    assertTrue(kept.decodeFailure().getMessage().contains("key 23"), "the Conway refusal is kept");
    assertEquals(1, judge.asked.size(), "only the transaction the Conway decoder refused is asked");
    assertArrayEquals(KEY_23_BODY, judge.asked.get(0));

    Accepting segregatedJudge = new Accepting();
    ConwayBlockBody segregated =
        ConwayBlockBody.decode(
            segments(MIN_BODY, KEY_23_BODY, wits, wits), false, 12, segregatedJudge);
    assertTrue(segregated.transactions().get(0).decoded());
    assertFalse(segregated.transactions().get(1).decoded());
    assertEquals(1, segregatedJudge.asked.size());
  }

  /** A bounded-field refusal has the same bound in both eras: it is never re-judged. */
  @Test
  void aTypedFieldRefusalIsNotHandedToTheDijkstraJudge() {
    Accepting judge = new Accepting();
    // [2, stake_credential, pool_keyhash] with a pool key hash of 27 bytes.
    byte[] shortPoolKeyHash =
        TailFieldFixtures.cert(cat(hex("8302"), TailFieldFixtures.KEY_CRED, h(27)));
    assertInstanceOf(
        TxFieldRefused.class,
        assertThrows(
            RuntimeException.class,
            () ->
                ConwayBlockBody.decodeNonSegregated(
                    nonSegregated(shortPoolKeyHash, hex("a0")), 12, judge)));
    assertTrue(judge.asked.isEmpty());
  }

  // ---- (+) the valid neighbours ----------------------------------------------------------------

  @Test
  void aWellFormedNativeScriptStaysDecodedInEveryBlockShape() {
    byte[] ok = witnessSetWithScript(PUBKEY_SCRIPT);
    assertTrue(ConwayBlockBody.decode(segments(MIN_BODY, ok)).transactions().get(0).decoded());
    ConwayBlockBody.BlockTransaction tx =
        ConwayBlockBody.decodeNonSegregated(
                nonSegregated(MIN_BODY, ok), 12, TxLevelProjection.CONWAY)
            .transactions()
            .get(0);
    assertTrue(tx.decoded());
    assertEquals(1, tx.witnessSet().nativeScripts().size());
    assertTrue(
        ConwayBlockBody.decode(segments(MIN_BODY, ok), false, 12, TxLevelProjection.CONWAY)
            .transactions()
            .get(0)
            .decoded());
  }

  @Test
  void theSeamsDefaultIsTheConwayRefusalItself() {
    IllegalStateException conwayRefusal = new IllegalStateException("conway refused");
    assertSame(
        conwayRefusal,
        assertThrows(
            IllegalStateException.class,
            () -> TxLevelProjection.CONWAY.requireEraDecodes(MIN_BODY, hex("a0"), conwayRefusal)));
  }
}
