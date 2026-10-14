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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * X64: a {@code value} constant (universe tag 13) in flat is plutus's encoding of the Value, read
 * as plutus reads it.
 *
 * <p><b>The rule.</b> plutus's {@code Flat} instance of {@code Value} encodes the nested map with
 * no type tags: a flat list (a 1 bit before each element, a 0 bit after the last) of currencies,
 * each a currency symbol (a flat byte string) and a flat list of (token name, quantity) pairs, the
 * quantity a zigzag integer. Its decoder reads the keys (at most 32 bytes) and the quantities
 * (within [-2^127, 2^127-1]) and builds the Value with {@code buildValueWith}, which fails on
 * currency symbols or token names not strictly ascending, an empty inner map and a zero quantity:
 * plutus 1.68.0.0 ({@code 0768946c}, the plutus of cardano-ledger {@code a8202cd7f3}) {@code
 * plutus-core/plutus-core/src/PlutusCore/Value.hs:97-103} ({@code K}), {@code :131-139} ({@code
 * Quantity}), {@code :217-228} ({@code Value}), {@code :564-621} ({@code buildValueWith}); plutus
 * 1.63.0.0 ({@code f92b7d7d}, the relays') {@code :89-95}, {@code :123-131}, {@code :209-220},
 * {@code :549-606}, the same rules. The ledger's script decoder takes the constant in every
 * language at every protocol version: it bounds only the size of a constant's type from protocol
 * version 11 ({@code plutus-ledger-api/src/PlutusLedgerApi/Common/SerialisedScript.hs:195-239},
 * identical at both releases).
 *
 * <p><b>The defect.</b> bean read a nested typed constant after the tag (a type tag list, then a
 * list of pairs), so it failed on upstream's bytes and did not check the Value at all.
 */
class Regression_x64_flat_value_constant_is_the_nested_map {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * Upstream's own bytes for {@code (program 1.0.0 (con value [(#00…00, [(#00…00, 1)])]))}, two
   * 32-byte keys: {@code unValueData/max-key-len.flat.expected} of the plutus 1.71.0.0 conformance
   * corpus, written by plutus's encoder.
   */
  private static final String UPSTREAM_MAX_KEY_LEN =
      "0100004ea120" + "00".repeat(32) + "0081" + "20" + "00".repeat(32) + "000201";

  /** Upstream's bytes for {@code (con value [(#aa, [(#aa, 1)]), (#bb, [(#bb, 2)])])}. */
  private static final String UPSTREAM_MULTI_CURRENCY =
      "0100004ea101aa008101aa00024101bb008101bb000401";

  /** Upstream's bytes for {@code (con value [(#, [(#, -100)])])}: empty keys, a negative amount. */
  private static final String UPSTREAM_NEGATIVE = "0100004ea1008100c70101";

  // ── upstream's encoding decodes, and bean writes it ─────────────────────

  /** (+) Upstream's bytes of a Value with two 32-byte keys decode to that Value. */
  @Test
  void upstreamsBytesOfAValueWithTheLongestKeysDecode() {
    byte[] flat = HEX.parseHex(UPSTREAM_MAX_KEY_LEN);
    assertEquals(
        value(cur(new byte[32], tok(new byte[32], 1))), constantOf(UplcFlatDecoder.decode(flat)));
    assertArrayEquals(
        flat, UplcFlatEncoder.encode(program(constantOf(UplcFlatDecoder.decode(flat)))));
  }

  /** (+) Two currencies, and empty keys with a negative amount, from upstream's bytes. */
  @Test
  void upstreamsBytesOfMultiCurrencyAndNegativeValuesDecode() {
    UplcAst.Const multi =
        value(cur(bytes(0xaa), tok(bytes(0xaa), 1)), cur(bytes(0xbb), tok(bytes(0xbb), 2)));
    assertEquals(multi, constantOf(UplcFlatDecoder.decode(HEX.parseHex(UPSTREAM_MULTI_CURRENCY))));
    assertArrayEquals(
        HEX.parseHex(UPSTREAM_MULTI_CURRENCY), UplcFlatEncoder.encode(program(multi)));

    UplcAst.Const negative = value(cur(new byte[0], tok(new byte[0], -100)));
    assertEquals(negative, constantOf(UplcFlatDecoder.decode(HEX.parseHex(UPSTREAM_NEGATIVE))));
    assertArrayEquals(HEX.parseHex(UPSTREAM_NEGATIVE), UplcFlatEncoder.encode(program(negative)));
  }

  /** (+) Hand-built: the empty Value, and a Value inside a {@code (list value)}. */
  @Test
  void theEmptyValueAndAListOfValuesDecode() {
    assertEquals(value(), constantOf(UplcFlatDecoder.decode(valueProgram(List.of()))));

    Bits b = Bits.header();
    b.typeTags(7, 5, 13);
    b.bit(1);
    b.valueBody(List.of(cur(bytes(0x01), tok(bytes(0x02), 3))));
    b.bit(1);
    b.valueBody(List.of());
    b.bit(0);
    UplcAst.Const decoded = constantOf(UplcFlatDecoder.decode(b.program()));
    assertEquals(
        new UplcAst.Const.ProtoList(
            UplcAst.Type.VALUE, List.of(value(cur(bytes(0x01), tok(bytes(0x02), 3))), value())),
        decoded);
  }

  /**
   * (+) The ledger decode takes a Value literal in every language at every protocol version (only
   * the type's size is bounded, from 11, and a Value's type has size 1).
   */
  @Test
  void theLedgerDecodeTakesAValueLiteralInEveryLanguage() {
    byte[] flat = HEX.parseHex(UPSTREAM_MULTI_CURRENCY);
    for (PlutusLanguage language :
        List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2, PlutusLanguage.PLUTUS_V3)) {
      for (int pv : new int[] {9, 10, 11}) {
        UplcAst.Program p = UplcFlatDecoder.decode(flat, language, pv);
        assertTrue(constantOf(p) instanceof UplcAst.Const.ValueValue, language + " at " + pv);
      }
    }
  }

  /**
   * (+) The neighbours of the refusals below: keys of 32 bytes, the quantity bounds, an empty
   * currency symbol, and a currency that extends the one before it (a shorter prefix sorts first).
   */
  @Test
  void theCanonicalNeighboursDecode() {
    BigInteger max = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
    BigInteger min = BigInteger.ONE.shiftLeft(127).negate();
    List<Cur> canonical =
        List.of(
            cur(new byte[0], tok(bytes(0x01), 5)),
            cur(bytes(0xaa), tok(bytes(0x01), max), tok(bytes(0x01, 0x00), min)),
            cur(bytes(0xaa, 0x00), tok(new byte[32], -1)),
            cur(filled(32, 0xff), tok(filled(32, 0xff), 1)));
    UplcAst.Const decoded = constantOf(UplcFlatDecoder.decode(valueProgram(canonical)));
    assertEquals(value(canonical.toArray(Cur[]::new)), decoded);
  }

  // ── what plutus refuses ─────────────────────────────────────────────────

  /** A currency symbol of 33 bytes is not a Value key ({@code Value.hs:97-103}). */
  @Test
  void aCurrencySymbolOf33BytesIsRefused() {
    refused("invalid Value key", cur(filled(33, 1), tok(bytes(0x01), 1)));
  }

  /** A token name of 33 bytes is not a Value key. */
  @Test
  void aTokenNameOf33BytesIsRefused() {
    refused("invalid Value key", cur(bytes(0x01), tok(filled(33, 1), 1)));
  }

  /** A quantity of 2^127 or below -2^127 is out of bounds ({@code Value.hs:131-139}). */
  @Test
  void aQuantityOutside128BitsIsRefused() {
    refused(
        "out of signed 128-bit integer bounds",
        cur(bytes(0x01), tok(bytes(0x01), BigInteger.ONE.shiftLeft(127))));
    refused(
        "out of signed 128-bit integer bounds",
        cur(
            bytes(0x01),
            tok(bytes(0x01), BigInteger.ONE.shiftLeft(127).negate().subtract(BigInteger.ONE))));
  }

  /**
   * Currency symbols out of order or repeated ({@code buildValueWith}, {@code Value.hs:595} at
   * 1.68.0.0, {@code :580} at 1.63.0.0).
   */
  @Test
  void currencySymbolsNotStrictlyAscendingAreRefused() {
    refused(
        "currency symbols not strictly ascending",
        cur(bytes(0xbb), tok(bytes(0x01), 1)),
        cur(bytes(0xaa), tok(bytes(0x01), 1)));
    refused(
        "currency symbols not strictly ascending",
        cur(bytes(0xaa), tok(bytes(0x01), 1)),
        cur(bytes(0xaa), tok(bytes(0x02), 1)));
    refused(
        "currency symbols not strictly ascending",
        cur(bytes(0xaa, 0x00), tok(bytes(0x01), 1)),
        cur(bytes(0xaa), tok(bytes(0x01), 1)));
  }

  /**
   * Token names out of order or repeated within a currency ({@code Value.hs:614}, {@code :599} at
   * 1.63.0.0).
   */
  @Test
  void tokenNamesNotStrictlyAscendingAreRefused() {
    refused(
        "token names not strictly ascending",
        cur(bytes(0xaa), tok(bytes(0x02), 1), tok(bytes(0x01), 1)));
    refused(
        "token names not strictly ascending",
        cur(bytes(0xaa), tok(bytes(0x01), 1), tok(bytes(0x01), 2)));
  }

  /** A currency with no tokens ({@code Value.hs:598}, {@code :583} at 1.63.0.0). */
  @Test
  void anEmptyInnerMapIsRefused() {
    refused("empty inner map", cur(bytes(0xaa)));
  }

  /** A zero quantity ({@code Value.hs:618}, {@code :603} at 1.63.0.0). */
  @Test
  void aZeroQuantityIsRefused() {
    refused("zero quantity", cur(bytes(0xaa), tok(bytes(0x01), 0)));
  }

  /** The refusal holds on the ledger decode too, in every language. */
  @Test
  void theLedgerDecodeRefusesANonCanonicalValue() {
    byte[] flat = valueProgram(List.of(cur(bytes(0xaa), tok(bytes(0x01), 0))));
    for (PlutusLanguage language :
        List.of(PlutusLanguage.PLUTUS_V1, PlutusLanguage.PLUTUS_V2, PlutusLanguage.PLUTUS_V3)) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class, () -> UplcFlatDecoder.decode(flat, language, 11));
      assertTrue(e.getMessage().contains("zero quantity"), e.getMessage());
    }
  }

  // ── helpers ─────────────────────────────────────────────────────────────

  private static void refused(String rule, Cur... currencies) {
    byte[] flat = valueProgram(List.of(currencies));
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(flat));
    assertTrue(e.getMessage().contains(rule), "expected '" + rule + "' but was: " + e.getMessage());
  }

  record Tok(byte[] name, BigInteger quantity) {}

  record Cur(byte[] symbol, List<Tok> tokens) {}

  private static Tok tok(byte[] name, long quantity) {
    return new Tok(name, BigInteger.valueOf(quantity));
  }

  private static Tok tok(byte[] name, BigInteger quantity) {
    return new Tok(name, quantity);
  }

  private static Cur cur(byte[] symbol, Tok... tokens) {
    return new Cur(symbol, List.of(tokens));
  }

  private static byte[] bytes(int... values) {
    byte[] out = new byte[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = (byte) values[i];
    }
    return out;
  }

  private static byte[] filled(int length, int value) {
    byte[] out = new byte[length];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }

  /** The Value bean holds for these entries (keys as lower-case hex). */
  private static UplcAst.Const value(Cur... currencies) {
    SortedMap<String, SortedMap<String, BigInteger>> assets = new TreeMap<>();
    for (Cur c : currencies) {
      SortedMap<String, BigInteger> tokens = new TreeMap<>();
      for (Tok t : c.tokens()) {
        tokens.put(HEX.formatHex(t.name()), t.quantity());
      }
      assets.put(HEX.formatHex(c.symbol()), tokens);
    }
    return new UplcAst.Const.ValueValue(assets);
  }

  private static UplcAst.Program program(UplcAst.Const c) {
    return new UplcAst.Program(new UplcAst.Version(1, 0, 0), new UplcAst.Term.Constant(c));
  }

  private static UplcAst.Const constantOf(UplcAst.Program p) {
    return ((UplcAst.Term.Constant) p.term()).value();
  }

  /** {@code (program 1.0.0 (con value <entries in the given order>))}, hand-built. */
  private static byte[] valueProgram(List<Cur> currencies) {
    Bits b = Bits.header();
    b.typeTags(13);
    b.valueBody(currencies);
    return b.program();
  }

  /** A flat bit stream written by hand, most significant bit first. */
  private static final class Bits {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private int current;
    private int used;

    /** Version 1.0.0 and the term tag of a constant (4). */
    static Bits header() {
      Bits b = new Bits();
      b.natural(BigInteger.ONE);
      b.natural(BigInteger.ZERO);
      b.natural(BigInteger.ZERO);
      b.bits(4, 4);
      return b;
    }

    void bit(int bit) {
      current = (current << 1) | bit;
      if (++used == 8) {
        out.write(current);
        current = 0;
        used = 0;
      }
    }

    void bits(int value, int width) {
      for (int i = width - 1; i >= 0; i--) {
        bit((value >> i) & 1);
      }
    }

    /** A constant's type: a 1 bit and a 4-bit tag per tag, then a 0 bit. */
    void typeTags(int... tags) {
      for (int tag : tags) {
        bit(1);
        bits(tag, 4);
      }
      bit(0);
    }

    /** 7-bit groups, least significant first, each after a "more" bit. */
    void natural(BigInteger n) {
      do {
        BigInteger rest = n.shiftRight(7);
        bit(rest.signum() > 0 ? 1 : 0);
        bits(n.intValue() & 0x7f, 7);
        n = rest;
      } while (n.signum() > 0);
    }

    void integer(BigInteger n) {
      natural(n.signum() >= 0 ? n.shiftLeft(1) : n.negate().shiftLeft(1).subtract(BigInteger.ONE));
    }

    /** Zero bits, then a one bit ending on a byte boundary. */
    void filler() {
      while (used != 7) {
        bit(0);
      }
      bit(1);
    }

    /** A flat byte string: a filler, then blocks of at most 255 bytes, then an empty block. */
    void byteString(byte[] data) {
      filler();
      for (int off = 0; off < data.length; off += 255) {
        int n = Math.min(255, data.length - off);
        out.write(n);
        out.write(data, off, n);
      }
      out.write(0);
    }

    /** A Value's flat body, in the order given (no sorting, no checks). */
    void valueBody(List<Cur> currencies) {
      for (Cur c : currencies) {
        bit(1);
        byteString(c.symbol());
        for (Tok t : c.tokens()) {
          bit(1);
          byteString(t.name());
          integer(t.quantity());
        }
        bit(0);
      }
      bit(0);
    }

    byte[] program() {
      filler();
      return out.toByteArray();
    }
  }
}
