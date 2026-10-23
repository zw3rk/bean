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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * PLT5-6: script-context coin/epoch fields are unsigned 64-bit magnitudes. A {@code coin} is a
 * uint64 held in a signed {@code long}, so one ≥ 2^63 reads negative — and a signed encoding would
 * put a negative {@code I} where upstream's unbounded {@code Coin} puts a positive one, a
 * script-context byte divergence the ledger's own conservation math ({@code ValueConservation.u64})
 * never has.
 *
 * <p>(-) A {@code Long.MIN_VALUE} coin/epoch (uint64 2^63) in the V3 fee, donation, withdrawals,
 * and {@code TxCert} deposit/retirement-epoch fields must decode as the positive integer 2^63. (+)
 * Ordinary values keep their exact encoding.
 */
final class Regression_plt5_6_script_context_unsigned_word64 {

  private static final BigInteger TWO_POW_63 = BigInteger.ONE.shiftLeft(63);
  private static final long HUGE = Long.MIN_VALUE; // uint64 2^63
  private static final int PV = 10;

  private static final byte[] OWN_TXID = filled(32, 0x11);

  private static byte[] rewardAccount() {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0; // testnet key-hash account
    account[28] = 0x07;
    return account;
  }

  private static Transaction txWith(long coin) {
    return new Transaction(
        OWN_TXID,
        List.of(new Transaction.Input(OWN_TXID, 0)),
        List.of(),
        coin, // fee
        0, // legacy withdrawals total
        coin, // donation
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.RegDRep(new Credential(false, filled(28, 0x33)), coin),
                new Cert.PoolRetire(filled(28, 0x44), coin))),
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        MultiAsset.EMPTY,
        List.of(),
        0,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount(), coin)),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY,
        false,
        List.of());
  }

  private static WitnessSet certRedeemer() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.CERT, 0, null, new byte[] {0x00}, 1_000_000, 1_000_000)));
  }

  private static UtxoEntry ownInputEntry() {
    return new UtxoEntry(
        1000, Credential.keyHash(filled(28, 0x22)), null, MultiAsset.EMPTY, null, null, null, 0);
  }

  /** Build the V3 ScriptContext and return its {@code TxInfo} (field 0 of the outer Constr). */
  private static Constr txInfo(long coin) {
    Transaction tx = txWith(coin);
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            WitnessSet.PlutusScript.Language.V3,
            certRedeemer().redeemers().getFirst(),
            tx,
            certRedeemer(),
            Map.of(new Transaction.Input(OWN_TXID, 0), ownInputEntry()),
            null,
            PV);
    Constr scriptContext = assertInstanceOf(Constr.class, parse(ctx));
    return assertInstanceOf(Constr.class, scriptContext.fields.get(0));
  }

  @Test
  void hugeFeeDonationWithdrawalsAndCertsArePositive() {
    // (-) every Word64 amount/epoch of 2^63 decodes as the positive integer 2^63.
    Constr info = txInfo(HUGE);
    assertEquals(TWO_POW_63, intOf(info.fields.get(3)), "V3 fee");
    Constr donation = assertInstanceOf(Constr.class, info.fields.get(15), "donation is Just");
    assertEquals(0, donation.tag, "donation is Just");
    assertEquals(TWO_POW_63, intOf(donation.fields.get(0)), "V3 donation");
    MapD wdrl = assertInstanceOf(MapD.class, info.fields.get(6), "wdrl");
    assertEquals(1, wdrl.entries.size(), "one withdrawal");
    assertEquals(TWO_POW_63, intOf(wdrl.entries.get(0).getValue()), "V3 withdrawal coin");
    Arr certs = assertInstanceOf(Arr.class, info.fields.get(5), "txCerts");
    assertEquals(2, certs.elements.size(), "two certs");
    Constr regDRep = assertInstanceOf(Constr.class, certs.elements.get(0));
    assertEquals(4, regDRep.tag, "RegDRep → TxCert Constr 4");
    assertEquals(TWO_POW_63, intOf(regDRep.fields.get(1)), "RegDRep deposit");
    Constr retire = assertInstanceOf(Constr.class, certs.elements.get(1));
    assertEquals(8, retire.tag, "PoolRetire → TxCert Constr 8");
    assertEquals(TWO_POW_63, intOf(retire.fields.get(1)), "PoolRetire epoch");
  }

  @Test
  void ordinaryValuesAreUnchanged() {
    // (+) small values keep their exact encoding.
    Constr info = txInfo(500_000L);
    assertEquals(BigInteger.valueOf(500_000L), intOf(info.fields.get(3)), "V3 fee");
    Arr certs = assertInstanceOf(Arr.class, info.fields.get(5), "txCerts");
    Constr regDRep = assertInstanceOf(Constr.class, certs.elements.get(0));
    assertEquals(BigInteger.valueOf(500_000L), intOf(regDRep.fields.get(1)), "RegDRep deposit");
    Constr retire = assertInstanceOf(Constr.class, certs.elements.get(1));
    assertEquals(BigInteger.valueOf(500_000L), intOf(retire.fields.get(1)), "PoolRetire epoch");
  }

  // ---- a minimal Plutus-Data CBOR walker that captures integers ----

  private sealed interface D permits Constr, Arr, IntD, Bytes, MapD, Other {}

  private record Constr(long tag, List<D> fields) implements D {}

  private record Arr(List<D> elements) implements D {}

  private record MapD(java.util.List<java.util.Map.Entry<D, D>> entries) implements D {}

  private record IntD(BigInteger value) implements D {}

  private record Bytes() implements D {}

  private record Other() implements D {}

  private static BigInteger intOf(D d) {
    return assertInstanceOf(IntD.class, d, "expected an integer, got " + d).value();
  }

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int major = r.peekMajorType();
    if (major == 6) {
      long tag = r.readTag();
      if (tag == 2 || tag == 3) {
        return new IntD(readBignum(r, tag));
      }
      long ct = tag >= 1280 ? tag - 1280 + 7 : tag - 121;
      long n = r.readArrayHeader();
      var fields = new java.util.ArrayList<D>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          fields.add(parse(r));
        }
      } else {
        for (long i = 0; i < n; i++) {
          fields.add(parse(r));
        }
      }
      return new Constr(ct, fields);
    }
    if (major == 0 || major == 1) {
      return new IntD(r.readBigInteger());
    }
    if (major == 2) {
      r.readByteString();
      return new Bytes();
    }
    if (major == 4) {
      long n = r.readArrayHeader();
      var elems = new java.util.ArrayList<D>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          elems.add(parse(r));
        }
      } else {
        for (long i = 0; i < n; i++) {
          elems.add(parse(r));
        }
      }
      return new Arr(elems);
    }
    if (major == 5) {
      long n = r.readMapHeader();
      var entries = new java.util.ArrayList<java.util.Map.Entry<D, D>>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          entries.add(java.util.Map.entry(parse(r), parse(r)));
        }
      } else {
        for (long i = 0; i < n; i++) {
          entries.add(java.util.Map.entry(parse(r), parse(r)));
        }
      }
      return new MapD(entries);
    }
    skip(r);
    return new Other();
  }

  private static BigInteger readBignum(CborReader r, long tag) {
    java.lang.foreign.MemorySegment segment = r.readByteString();
    byte[] bytes = new byte[(int) segment.byteSize()];
    java.lang.foreign.MemorySegment.ofArray(bytes).copyFrom(segment);
    BigInteger magnitude = new BigInteger(1, bytes);
    return tag == 2 ? magnitude : BigInteger.valueOf(-1).subtract(magnitude);
  }

  private static void skip(CborReader r) {
    switch (r.peekMajorType()) {
      case 0, 1 -> r.readBigInteger();
      case 2 -> r.readByteString();
      case 4 -> {
        long n = r.readArrayHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
          }
        }
      }
      case 5 -> {
        long n = r.readMapHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
            skip(r);
          }
        }
      }
      case 6 -> parse(r);
      default -> throw new IllegalStateException("unexpected CBOR major type " + r.peekMajorType());
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
