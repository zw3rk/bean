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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.consensus.runtime.StandaloneTxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.StrictTxArityCheck;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * C1/C5/C6 of reports/ENV-SECURITY.md (WS71): every bean reader of the standalone transaction
 * envelope gives the upstream verdict on the same bytes. The readers are {@code
 * ConwayTx.decodeTransaction} (N2C/mempool, the UTxO and σ EB folds), {@code
 * DijkstraTx.decodeTransaction} (Gate B), {@code StandaloneTxEnvelope.open} (governance EB fold,
 * hierarchy detection), {@code TxSubmission2Server.txIdOf} (N2N ingest) and {@code
 * StrictTxArityCheck.inspect} (monitor band, projections).
 *
 * <p>The upstream verdicts are those of {@code decodeRecordNamed} over the Alonzo/Conway decoder
 * (cardano-ledger {@code a8202cd7f3}, {@code Alonzo/Tx.hs:537-553}) and the Dijkstra top-level
 * decoder ({@code d93c6546}, {@code Dijkstra/Tx.hs:146-163}): the flag is present iff the next
 * token is a bool; the record size is 4 with it and 3 without; a definite header must equal it
 * ({@code Decoder.hs:1358-1365}); an indefinite record must end on the break ({@code
 * Decoder.hs:690-698}); the aux slot is {@code null} or aux data, never a bool ({@code
 * TxAuxData.hs:302-313}); {@code decodeFull} refuses trailing bytes. Dijkstra refuses the flag
 * {@code false} ({@code Dijkstra/Tx.hs:156}). Shape names follow ENV-SECURITY's probe table.
 */
final class Regression_d_env_one_envelope_grammar {

  private static final HexFormat HEX = HexFormat.of();

  // {0: [[txid#1, 0]], 1: [], 2: 0} and an empty witness set — the probe's parts.
  private static final String B =
      "a30081825820000000000000000000000000000000000000000000000000000000000000000100018002" + "00";
  private static final String W = "a0";

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  private static final Method TX_ID_OF;

  static {
    try {
      TX_ID_OF = TxSubmission2Server.class.getDeclaredMethod("txIdOf", byte[].class);
      TX_ID_OF.setAccessible(true);
    } catch (NoSuchMethodException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static byte[] txIdOf(byte[] tx) {
    try {
      return (byte[]) TX_ID_OF.invoke(null, (Object) tx);
    } catch (InvocationTargetException e) {
      throw (RuntimeException) e.getCause();
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Each reader, reduced to the body it names (a reject throws). */
  private static Map<String, Function<byte[], byte[]>> readers() {
    Map<String, Function<byte[], byte[]>> readers = new LinkedHashMap<>();
    readers.put("ConwayTx.decodeTransaction", b -> ConwayTx.decodeTransaction(b).rawBody());
    readers.put("DijkstraTx.decodeTransaction", b -> DijkstraTx.decodeTransaction(b).rawBody());
    readers.put("StandaloneTxEnvelope.open", b -> StandaloneTxEnvelope.open(b).rawBody());
    readers.put("TxSubmission2Server.txIdOf", Regression_d_env_one_envelope_grammar::txIdOf);
    readers.put(
        "StrictTxArityCheck.inspect",
        b -> {
          StrictTxArityCheck.inspect(b);
          return null;
        });
    return readers;
  }

  /** Every reader accepts and names the same body; the txid is Blake2b-256 of that body. */
  private static void assertAcceptedByEveryReader(String label, byte[] tx) {
    byte[] body = HEX.parseHex(B);
    List<String> failures = new ArrayList<>();
    for (Map.Entry<String, Function<byte[], byte[]>> r : readers().entrySet()) {
      try {
        byte[] named = r.getValue().apply(tx);
        if (named == null) {
          continue; // StrictTxArityCheck names no body
        }
        byte[] expected =
            r.getKey().endsWith("txIdOf") ? Blake2b.hash256(body) : body; // txid or body slice
        if (!java.util.Arrays.equals(expected, named)) {
          failures.add(r.getKey() + " named a different body");
        }
      } catch (RuntimeException e) {
        failures.add(r.getKey() + " rejected: " + e);
      }
    }
    if (!failures.isEmpty()) {
      fail(label + " must be accepted by every reader, identically: " + failures);
    }
  }

  /** Every reader rejects. */
  private static void assertRejectedByEveryReader(String label, byte[] tx) {
    List<String> accepted = new ArrayList<>();
    for (Map.Entry<String, Function<byte[], byte[]>> r : readers().entrySet()) {
      try {
        r.getValue().apply(tx);
        accepted.add(r.getKey());
      } catch (RuntimeException expected) {
        // the verdict under test
      }
    }
    if (!accepted.isEmpty()) {
      fail(label + " must be rejected by every reader, but accepted by " + accepted);
    }
  }

  // ---- (+) the shapes upstream accepts -----------------------------------------------------

  @Test
  void s1_definiteWithTheFlagIsAcceptedByEveryReader() {
    assertAcceptedByEveryReader("S1 84 B W true null", cat("84", B, W, "f5", "f6"));
  }

  @Test
  void s2_definiteWithoutTheFlagIsAcceptedByEveryReader() {
    assertAcceptedByEveryReader("S2 83 B W null", cat("83", B, W, "f6"));
  }

  @Test
  void s3_indefiniteWithTheFlagIsAcceptedByEveryReader() {
    assertAcceptedByEveryReader("S3 9f B W true null ff", cat("9f", B, W, "f5", "f6", "ff"));
  }

  @Test
  void s4_indefiniteWithoutTheFlagIsAcceptedByEveryReader() {
    assertAcceptedByEveryReader("S4 9f B W null ff", cat("9f", B, W, "f6", "ff"));
  }

  @Test
  void s13_aNonMinimalHeaderIsAcceptedByEveryReader() {
    assertAcceptedByEveryReader("S13 98 04 B W true null", cat("9804", B, W, "f5", "f6"));
  }

  @Test
  void s20_anIndefiniteAuxMapIsAcceptedByEveryReader() {
    assertAcceptedByEveryReader("S20 9f B W true bf ff ff", cat("9f", B, W, "f5", "bfff", "ff"));
  }

  @Test
  void s3_andS4_bothEraDecodersSliceTheSameParts() {
    for (byte[] tx : List.of(cat("9f", B, W, "f5", "f6", "ff"), cat("9f", B, W, "f6", "ff"))) {
      ConwayTx.DecodedTransaction c = ConwayTx.decodeTransaction(tx);
      DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(tx);
      assertAll(
          () -> assertArrayEquals(c.rawBody(), d.rawBody()),
          () -> assertArrayEquals(c.rawWitnessSet(), d.rawWitnessSet()),
          () -> assertArrayEquals(c.rawAuxiliaryData(), d.rawAuxiliaryData()),
          () -> assertTrue(c.valid() && d.valid()));
    }
  }

  // ---- C2: the flag false, by era ----------------------------------------------------------

  @Test
  void s5_indefiniteWithFalseIsValidFalseInConwayAndRejectedInDijkstra() {
    byte[] s5 = cat("9f", B, W, "f4", "f6", "ff");
    List<String> wrong = new ArrayList<>();
    try {
      if (ConwayTx.decodeTransaction(s5).valid()) {
        wrong.add("ConwayTx read valid=true");
      }
    } catch (RuntimeException e) {
      wrong.add("ConwayTx rejected: " + e);
    }
    try {
      DijkstraTx.decodeTransaction(s5);
      wrong.add("DijkstraTx accepted");
    } catch (IllegalStateException expected) {
      // "Value `false` not allowed for `isPhase2Valid`"
    }
    try {
      if (StandaloneTxEnvelope.open(s5).valid()) {
        wrong.add("open read valid=true");
      }
    } catch (RuntimeException e) {
      wrong.add("open rejected: " + e);
    }
    try {
      txIdOf(s5);
      StrictTxArityCheck.inspect(s5);
    } catch (RuntimeException e) {
      wrong.add("an era-neutral reader rejected the structurally valid S5: " + e);
    }
    assertTrue(wrong.isEmpty(), wrong.toString());
  }

  @Test
  void s14_definiteWithFalseAgreesWithS5() {
    byte[] s14 = cat("84", B, W, "f4", "f6");
    assertFalse(ConwayTx.decodeTransaction(s14).valid());
    assertFalse(StandaloneTxEnvelope.open(s14).valid());
    assertEquals(
        IllegalStateException.class,
        thrown(() -> DijkstraTx.decodeTransaction(s14)).getClass(),
        "Dijkstra refuses false");
  }

  private static RuntimeException thrown(Runnable r) {
    try {
      r.run();
    } catch (RuntimeException e) {
      return e;
    }
    throw new AssertionError("expected a reject");
  }

  // ---- (-) the shapes upstream rejects -----------------------------------------------------

  @Test
  void s6_trailingBytesAreRejectedByEveryReader() {
    assertRejectedByEveryReader("S6 9f B W true null ff 00", cat("9f", B, W, "f5", "f6", "ff00"));
  }

  @Test
  void s7_aFlagWithNoAuxIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S7 9f B W true ff", cat("9f", B, W, "f5", "ff"));
  }

  @Test
  void s8_excessTermsAreRejectedByEveryReader() {
    assertRejectedByEveryReader(
        "S8 9f B W true null null ff", cat("9f", B, W, "f5", "f6", "f6", "ff"));
  }

  @Test
  void s9_aBreakBeforeAuxIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S9 9f B W ff", cat("9f", B, W, "ff"));
  }

  @Test
  void s10_aHeaderOfFiveIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S10 85 B W true null", cat("85", B, W, "f5", "f6"));
  }

  @Test
  void s11_aHeaderOfTwoIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S11 82 B W null", cat("82", B, W, "f6"));
  }

  @Test
  void s12_fourItemsWithoutTheFlagAreRejectedByEveryReader() {
    assertRejectedByEveryReader("S12 84 B W null null", cat("84", B, W, "f6", "f6"));
  }

  @Test
  void s15_aMissingBreakIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S15 9f B W true null", cat("9f", B, W, "f5", "f6"));
  }

  @Test
  void s16_aHeaderOfThreeWithTheFlagIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S16 83 B W true null", cat("83", B, W, "f5", "f6"));
  }

  @Test
  void s18_aBoolAuxIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S18 84 B W true true", cat("84", B, W, "f5", "f5"));
  }

  @Test
  void s19_aBoolAuxInAnIndefiniteEnvelopeIsRejectedByEveryReader() {
    assertRejectedByEveryReader("S19 9f B W true true ff", cat("9f", B, W, "f5", "f5", "ff"));
  }
}
