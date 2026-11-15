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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;

/**
 * NDC-2 test fixtures: Plutus scripts that do and do not {@code deserialiseScript}, and the
 * smallest transactions that carry them as a witness, an output reference script or a
 * collateral-return reference script.
 */
final class NdcWellFormedFixture {

  /** A script that decodes whole at every language and protocol version this suite uses. */
  static final String PASS = "(program 1.0.0 (lam ctx (con unit ())))";

  static final WitnessSet.PlutusScript.Language V1 = WitnessSet.PlutusScript.Language.V1;
  static final WitnessSet.PlutusScript.Language V2 = WitnessSet.PlutusScript.Language.V2;
  static final WitnessSet.PlutusScript.Language V3 = WitnessSet.PlutusScript.Language.V3;

  private NdcWellFormedFixture() {}

  /** One CBOR byte-string wrapper around {@code flat}, as on chain (the script's own bytes). */
  static byte[] wrapped(byte[] flat) {
    return new CborWriter().writeBytes(flat).toByteArray();
  }

  static byte[] flat(String program) {
    return UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(program)));
  }

  static byte[] flat(UplcAst.Program program) {
    return UplcFlatEncoder.encode(program);
  }

  static WitnessSet.PlutusScript script(WitnessSet.PlutusScript.Language language, byte[] cbor) {
    return new WitnessSet.PlutusScript(language, cbor);
  }

  /** A well-formed script of {@code language}. */
  static WitnessSet.PlutusScript good(WitnessSet.PlutusScript.Language language) {
    return script(language, wrapped(flat(PASS)));
  }

  /**
   * A script whose flat does not decode: the version header with no term (the 00256 shape, "plutus
   * witness script that cannot be flat decoded"). {@code variant} 0..2 gives three distinct such
   * scripts: header 1.0.0; header 1.1.0; header 1.0.0 then a {@code lam} tag whose body is cut off.
   */
  static WitnessSet.PlutusScript truncated(WitnessSet.PlutusScript.Language language, int variant) {
    byte[] bytes =
        switch (variant) {
          case 0 -> new byte[] {0x01, 0x00, 0x00};
          case 1 -> new byte[] {0x01, 0x01, 0x00};
          case 2 -> new byte[] {0x01, 0x00, 0x00, 0x20};
          default -> throw new IllegalArgumentException("variant " + variant);
        };
    return script(language, wrapped(bytes));
  }

  /** {@code (program M.m.p term)}'s wrapped flat. */
  static byte[] program(int major, int minor, int patch, UplcAst.Term term) {
    return wrapped(flat(new UplcAst.Program(new UplcAst.Version(major, minor, patch), term)));
  }

  static UplcAst.Term unit() {
    return new UplcAst.Term.Constant(new UplcAst.Const.UnitValue());
  }

  static UplcAst.Term builtin(int index) {
    return new UplcAst.Term.Builtin(index);
  }

  static UplcAst.Term constr() {
    return new UplcAst.Term.Constr(BigInteger.ZERO, List.of());
  }

  /** Hand-written flat: the bounds bean's AST has (int version components, int indices) do not. */
  private static final class FlatBits {
    private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    private int cur;
    private int n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.write(cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) {
        bit((v >> i) & 1);
      }
    }

    void natural(BigInteger value) {
      BigInteger v = value;
      do {
        int chunk = v.and(BigInteger.valueOf(0x7f)).intValue();
        v = v.shiftRight(7);
        bit(v.signum() != 0 ? 1 : 0);
        bits(chunk, 7);
      } while (v.signum() != 0);
    }

    /** {@code value} in exactly {@code chunks} 7-bit chunks, the high ones zero-padded. */
    void paddedNatural(BigInteger value, int chunks) {
      BigInteger v = value;
      for (int i = 0; i < chunks; i++) {
        bit(i + 1 < chunks ? 1 : 0);
        bits(v.and(BigInteger.valueOf(0x7f)).intValue(), 7);
        v = v.shiftRight(7);
      }
    }

    byte[] finish() {
      while (n != 7) {
        bit(0);
      }
      bit(1); // the filler: zeros to the byte boundary, ending in a one
      return out.toByteArray();
    }
  }

  /**
   * {@link #flatVariableProgram} with the index written in exactly {@code chunks} chunks, the high
   * ones zero: upstream's {@code dWord64} decodes at most ten (the tenth carrying only bit 63), so
   * eleven is a script {@code deserialiseScript} refuses whatever the value.
   */
  static byte[] flatVariableProgramPadded(BigInteger index, int chunks) {
    FlatBits w = new FlatBits();
    w.natural(BigInteger.ONE);
    w.natural(BigInteger.ZERO);
    w.natural(BigInteger.ZERO);
    w.bits(2, 4); // LAMBDA
    w.bits(0, 4); // VAR
    w.paddedNatural(index, chunks);
    return w.finish();
  }

  /**
   * {@code (program major.minor.patch (con unit ()))} with the version components written as the
   * unbounded Naturals upstream decodes (PlutusCore/FlatInstances.hs:176-178).
   */
  static byte[] flatUnitProgram(BigInteger major, BigInteger minor, BigInteger patch) {
    FlatBits w = new FlatBits();
    w.natural(major);
    w.natural(minor);
    w.natural(patch);
    w.bits(4, 4); // CONST
    w.bit(1);
    w.bits(3, 4); // type list [unit]
    w.bit(0);
    return w.finish();
  }

  /**
   * {@code (program 1.0.0 (lam x (var index)))}, the de Bruijn index written as the Word64 upstream
   * decodes (DeBruijn/Internal.hs:102). A free variable for a large index: a phase-2 failure.
   */
  static byte[] flatVariableProgram(BigInteger index) {
    FlatBits w = new FlatBits();
    w.natural(BigInteger.ONE);
    w.natural(BigInteger.ZERO);
    w.natural(BigInteger.ZERO);
    w.bits(2, 4); // LAMBDA
    w.bits(0, 4); // VAR
    w.natural(index);
    return w.finish();
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Babbage-form output with an optional script_ref, as {@code {0: addr, 1: coin, 3: ref}}. */
  static byte[] output(long coin, WitnessSet.PlutusScript reference) {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = (byte) 0x60; // enterprise, network 0
    CborWriter w = new CborWriter().writeMapHeader(reference == null ? 2 : 3);
    w.writeUInt(0).writeBytes(address).writeUInt(1).writeUInt(coin);
    if (reference != null) {
      w.writeUInt(3).writeCborInCbor(scriptRef(reference));
    }
    return w.toByteArray();
  }

  /** {@code script = [type, plutus_vN bytes]}. */
  static byte[] scriptRef(WitnessSet.PlutusScript script) {
    int type =
        switch (script.language()) {
          case V1 -> 1;
          case V2 -> 2;
          case V3 -> 3;
          case V4 -> 4;
        };
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(type)
        .writeBytes(script.cbor())
        .toByteArray();
  }

  /**
   * A redeemer-less standalone transaction {@code [body, wits, true, null]} spending {@code in}
   * into one output that carries {@code outputReference} (may be null), and, when {@code
   * collateral} is non-null, naming it as collateral with a collateral-return output carrying
   * {@code collateralReturnReference}. Fee 0; the output takes the whole input coin.
   */
  static byte[] transfer(
      Transaction.Input in,
      long coin,
      WitnessSet.PlutusScript outputReference,
      Transaction.Input collateral,
      WitnessSet.PlutusScript collateralReturnReference) {
    CborWriter body = new CborWriter().writeMapHeader(collateral == null ? 3 : 5);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(in.txId())
        .writeUInt(in.index());
    body.writeUInt(1).writeArrayHeader(1).writeEncoded(output(coin, outputReference));
    body.writeUInt(2).writeUInt(0);
    if (collateral != null) {
      body.writeUInt(13)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(collateral.txId())
          .writeUInt(collateral.index());
      body.writeUInt(16).writeEncoded(output(1_000_000L, collateralReturnReference));
    }
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
