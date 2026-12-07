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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Persisting and reloading the ledger state (UTxO + tip) byte-deterministically. */
final class LedgerSnapshotTest {

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input in(int b) {
    return new Transaction.Input(fill(32, b), 0);
  }

  private static Map<Transaction.Input, UtxoEntry> sampleUtxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in(0x0A), new UtxoEntry(1000, Credential.keyHash(fill(28, 0x11)), MultiAsset.EMPTY));
    AssetId asset = new AssetId(fill(28, 0x22), new byte[] {0x42});
    utxo.put(
        in(0x0B),
        new UtxoEntry(
            2000,
            Credential.scriptHash(fill(28, 0x33)),
            new MultiAsset(Map.of(asset, BigInteger.valueOf(5)))));
    utxo.put(in(0x0C), new UtxoEntry(3000, null, MultiAsset.EMPTY)); // Byron / unresolved
    return utxo;
  }

  @Test
  void roundTripsAndReEncodesByteIdentically() {
    Map<Transaction.Input, UtxoEntry> utxo = sampleUtxo();
    LedgerPoint tip = new LedgerPoint(100, fill(32, 0xAB));

    byte[] bytes1 = LedgerSnapshot.encode(tip, utxo);
    LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(bytes1);
    assertEquals(tip, loaded.tip());
    assertEquals(utxo, loaded.utxo(), "reloaded UTxO equals the original");

    byte[] bytes2 = LedgerSnapshot.encode(loaded.tip(), loaded.utxo());
    assertArrayEquals(bytes1, bytes2, "encoding is deterministic: reload re-encodes identically");
  }

  /**
   * A UTxO asset quantity spans the full unsigned 64-bit range (Word64 {@code positive_coin}), so
   * the snapshot round trip must preserve a value above {@code 2^63-1} exactly — never wrap it to a
   * negative. The encoder writes {@code writeUInt(quantity.longValue())} (the low-64 bits, which
   * {@code writeUInt} emits as a canonical unsigned uint64) and the decoder reads {@code
   * readBigInteger} (unsigned). This pins that pairing at the boundary so a future "cleanup" of
   * either side can't silently corrupt large quantities — the same failure mode that bit {@link
   * MaryCompactValue} (regression {@code Regression_word64_asset_quantity_unsigned}).
   */
  @Test
  void roundTripsAssetQuantityAcrossTheUnsignedBoundary() {
    BigInteger twoPow64 = BigInteger.ONE.shiftLeft(64);
    for (BigInteger q :
        new BigInteger[] {
          BigInteger.valueOf(Long.MAX_VALUE), // 2^63 - 1
          BigInteger.ONE.shiftLeft(63), // 2^63 (first value a signed read would wrap)
          twoPow64.subtract(BigInteger.ONE) // 2^64 - 1 (max Word64)
        }) {
      AssetId asset = new AssetId(fill(28, 0x44), new byte[] {0x5A});
      Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
      utxo.put(
          in(0x0D),
          new UtxoEntry(
              7000, Credential.keyHash(fill(28, 0x55)), new MultiAsset(Map.of(asset, q))));
      LedgerPoint tip = new LedgerPoint(200, fill(32, 0xCD));

      byte[] bytes1 = LedgerSnapshot.encode(tip, utxo);
      LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(bytes1);
      BigInteger decoded = loaded.utxo().get(in(0x0D)).assets().quantities().get(asset);
      assertEquals(q, decoded, "quantity " + q + " survives the snapshot round trip");
      assertTrue(decoded.signum() > 0, "a Word64 quantity is never reloaded as negative");
      assertArrayEquals(bytes1, LedgerSnapshot.encode(loaded.tip(), loaded.utxo()));
    }
  }

  /**
   * T89 (S5-R6-C1) — an indefinite-length entries array is refused up front: the loop bound must be
   * definite, so a {@code 0x9f} count fails the load instead of decoding to an empty snapshot (or
   * looping on the break).
   */
  @Test
  void anIndefiniteEntriesArrayIsRefused() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4).writeUInt(1).writeUInt(100).writeBytes(fill(32, 0xAB));
    byte[] prefix = w.toByteArray();
    byte[] evil = new byte[prefix.length + 2];
    System.arraycopy(prefix, 0, evil, 0, prefix.length);
    evil[prefix.length] = (byte) 0x9F;
    evil[prefix.length + 1] = (byte) 0xFF;

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> LedgerSnapshot.decode(evil));
    assertTrue(
        refused.getMessage().contains("definite-length"),
        "the refusal names the bound, was: " + refused.getMessage());
  }

  /**
   * T89 (S5-R6-C1) — a huge definite count preallocates at most 64k slots, then fails at EOF: the
   * capacity hint is clamped, so a {@code 2^30}-entry claim with one entry behind it throws a clean
   * end-of-input error instead of sizing a gigabyte table for the first put.
   */
  @Test
  void aHugeEntryCountFailsAtEofInsteadOfPreallocating() {
    Map<Transaction.Input, UtxoEntry> one = new HashMap<>();
    one.put(in(0x0A), new UtxoEntry(1000, Credential.keyHash(fill(28, 0x11)), MultiAsset.EMPTY));
    byte[] good = LedgerSnapshot.encode(new LedgerPoint(100, fill(32, 0xAB)), one);
    // Splice: keep [version, slot, hash], then declare 2^30 entries over the single encoded one.
    CborReader probe = new CborReader(MemorySegment.ofArray(good));
    probe.readArrayHeader();
    probe.readUInt();
    probe.readUInt();
    probe.readByteString();
    int cut = Math.toIntExact(probe.position());
    byte[] evil = new byte[cut + 9 + (good.length - cut - 1)];
    System.arraycopy(good, 0, evil, 0, cut);
    // 0x9B + 8-byte big-endian 2^30.
    byte[] huge = {(byte) 0x9B, 0, 0, 0, 0, 0x40, 0, 0, 0};
    System.arraycopy(huge, 0, evil, cut, huge.length);
    System.arraycopy(good, cut + 1, evil, cut + huge.length, good.length - cut - 1);

    assertThrows(
        CborException.class,
        () -> LedgerSnapshot.decode(evil),
        "the clamped hint must run out of bytes, not memory");
  }

  /**
   * T90 (S5-R6-C2) — bytes past the last entry are refused: a snapshot is exactly its four
   * top-level items, so a trailing byte fails the load instead of hiding a second payload.
   */
  @Test
  void trailingBytesAreRefused() {
    byte[] good = LedgerSnapshot.encode(new LedgerPoint(100, fill(32, 0xAB)), sampleUtxo());
    byte[] evil = Arrays.copyOf(good, good.length + 1);
    evil[good.length] = 0x00;

    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> LedgerSnapshot.decode(evil));
    assertTrue(
        refused.getMessage().contains("trailing bytes"),
        "the refusal names the cause, was: " + refused.getMessage());
  }

  @Test
  void roundTripsReferenceScripts() {
    // HE-C1: a reference script created on the live chain must survive bean's snapshot save/resume
    // —
    // otherwise a post-resume validator that references it reports "no Plutus script found". The v1
    // format dropped it; v2 carries the [tag, cbor, hash, size] tuple per entry.
    WitnessSet.PlutusScript refScript =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3,
            new byte[] {0x01, 0x01, 0x00, 0x24, (byte) 0x80, 0x01});
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in(0x0E),
        new UtxoEntry(
            2_000_000, Credential.scriptHash(fill(28, 0x66)), MultiAsset.EMPTY, refScript));
    utxo.put(
        in(0x0F),
        new UtxoEntry(1_000_000, Credential.keyHash(fill(28, 0x77)), MultiAsset.EMPTY)); // no ref
    LedgerPoint tip = new LedgerPoint(300, fill(32, 0xEF));

    byte[] bytes1 = LedgerSnapshot.encode(tip, utxo);
    LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(bytes1);

    UtxoEntry withRef = loaded.utxo().get(in(0x0E));
    assertEquals(
        WitnessSet.PlutusScript.Language.V3,
        withRef.referenceScript().language(),
        "reference-script language preserved");
    assertArrayEquals(
        refScript.cbor(), withRef.referenceScript().cbor(), "reference-script bytes preserved");
    assertArrayEquals(
        refScript.scriptHash(), withRef.referenceScriptHash(), "reference-script hash preserved");
    assertTrue(
        loaded.utxo().get(in(0x0F)).referenceScript() == null, "a no-ref entry stays no-ref");

    assertArrayEquals(
        bytes1,
        LedgerSnapshot.encode(loaded.tip(), loaded.utxo()),
        "v2 encoding is deterministic across a reload");
  }

  @Test
  void roundTripsNativeReferenceScriptBody() {
    byte[] raw =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(0)
            .toByteArray();
    WitnessSet.NativeScriptWitness nativeScript =
        new WitnessSet.NativeScriptWitness(NativeScript.hashOf(raw), NativeScript.decode(raw), raw);
    UtxoEntry entry =
        new UtxoEntry(
            2_000_000,
            Credential.keyHash(fill(28, 0x11)),
            null,
            MultiAsset.EMPTY,
            null,
            nativeScript,
            nativeScript.scriptHash(),
            null,
            raw.length);
    LedgerPoint tip = new LedgerPoint(301, fill(32, 0xEE));

    byte[] encoded = LedgerSnapshot.encode(tip, Map.of(in(0x10), entry));
    UtxoEntry decoded = LedgerSnapshot.decode(encoded).utxo().get(in(0x10));
    assertArrayEquals(raw, decoded.referenceNativeScript().rawScript());
    assertArrayEquals(nativeScript.scriptHash(), decoded.referenceScriptHash());
    assertArrayEquals(
        encoded,
        LedgerSnapshot.encode(tip, Map.of(in(0x10), decoded)),
        "native reference scripts retain deterministic v2 snapshot encoding");
  }

  @Test
  void roundTripsBootstrapAuthorizationAddress() {
    Addresses.PaymentAddress.Bootstrap address =
        new Addresses.PaymentAddress.Bootstrap(
            fill(28, 0x42), new byte[] {(byte) 0xa1, 0x02, 0x41, 0x00}, 0, 0);
    UtxoEntry entry =
        new UtxoEntry(1_000, null, null, MultiAsset.EMPTY, null, null, null, null, 0, address);
    LedgerPoint tip = new LedgerPoint(302, fill(32, 0xED));

    byte[] encoded = LedgerSnapshot.encode(tip, Map.of(in(0x11), entry));
    UtxoEntry decoded = LedgerSnapshot.decode(encoded).utxo().get(in(0x11));
    Addresses.PaymentAddress.Bootstrap decodedAddress =
        assertInstanceOf(Addresses.PaymentAddress.Bootstrap.class, decoded.paymentAddress());

    assertArrayEquals(address.root(), decodedAddress.root());
    assertArrayEquals(address.attributesCbor(), decodedAddress.attributesCbor());
    assertEquals(address.addressType(), decodedAddress.addressType());
    assertEquals(address.networkId(), decodedAddress.networkId());
    assertArrayEquals(encoded, LedgerSnapshot.encode(tip, Map.of(in(0x11), decoded)));
  }

  @Test
  void legacySnapshotsReloadButBootstrapEnforcementFailsClosedWithoutAuthorizationFields() {
    for (int version : new int[] {1, 2}) {
      Transaction.Input input = in(0x12 + version);
      CborWriter writer =
          new CborWriter()
              .writeArrayHeader(4)
              .writeUInt(version)
              .writeUInt(303)
              .writeBytes(fill(32, 0xEC))
              .writeArrayHeader(1)
              .writeArrayHeader(version == 1 ? 6 : 7)
              .writeBytes(input.txId())
              .writeUInt(input.index())
              .writeUInt(1_000)
              .writeUInt(0)
              .writeBytes(new byte[0])
              .writeArrayHeader(0);
      if (version == 2) {
        writer
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeBytes(new byte[0])
            .writeBytes(new byte[0])
            .writeUInt(0);
      }

      LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(writer.toByteArray());
      assertInstanceOf(
          Addresses.PaymentAddress.Unknown.class, loaded.utxo().get(input).paymentAddress());
      byte[] txId = fill(32, 0x44 + version);
      byte[] outputAddress = fill(29, 0);
      outputAddress[0] = 0x61;
      Transaction spend =
          new Transaction(
              txId,
              java.util.List.of(input),
              java.util.List.of(
                  new Transaction.Output(outputAddress, Transaction.Value.ada(1_000))),
              0);
      LedgerValidator validator = new LedgerValidator(loaded.utxo(), null, 1);
      validator.setBootstrapWitnessEnforce(true);
      assertThrows(
          ValidationException.class,
          () -> validator.applyTransaction(spend, new WitnessSet(java.util.List.of())),
          "snapshot v" + version + " cannot silently authorize a null-credential input");
    }
  }

  @Test
  void ledgerDbWritesAndReloads() {
    Map<Transaction.Input, UtxoEntry> utxo = sampleUtxo();
    LedgerPoint tip = new LedgerPoint(100, fill(32, 0xAB));
    LedgerDb db = new LedgerDb(utxo, tip, 10);

    LedgerDb reloaded = LedgerDb.fromSnapshot(db.writeSnapshot(), 10);
    assertEquals(db.tip(), reloaded.tip());
    assertEquals(db.utxoSize(), reloaded.utxoSize());
    assertTrue(reloaded.contains(in(0x0B)));
    assertEquals(2000, reloaded.get(in(0x0B)).coin());
  }

  @Test
  void roundTripsShelleyStakingPointerAndStakingCredential() {
    Credential payCred = Credential.keyHash(fill(28, 0x21));
    Credential stakeCred = Credential.scriptHash(fill(28, 0x22));
    Addresses.StakePointer ptr = new Addresses.StakePointer(42_000L, 7, 3);

    UtxoEntry ptrEntry =
        new UtxoEntry(
            1_500_000,
            payCred,
            null,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Shelley(payCred, ptr));
    UtxoEntry baseEntry =
        new UtxoEntry(
            2_500_000,
            payCred,
            stakeCred,
            MultiAsset.EMPTY,
            null,
            null,
            null,
            null,
            0,
            new Addresses.PaymentAddress.Shelley(payCred));

    LedgerPoint tip = new LedgerPoint(400, fill(32, 0xCC));
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(in(0x31), ptrEntry, in(0x32), baseEntry);
    byte[] encoded = LedgerSnapshot.encode(tip, utxo);
    LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(encoded);

    UtxoEntry reloadedPtr = loaded.utxo().get(in(0x31));
    assertEquals(ptr, reloadedPtr.stakingPointer());
    assertEquals(ptrEntry, reloadedPtr);

    UtxoEntry reloadedBase = loaded.utxo().get(in(0x32));
    assertEquals(stakeCred, reloadedBase.stakingCredential());
    assertEquals(baseEntry, reloadedBase);

    assertArrayEquals(encoded, LedgerSnapshot.encode(loaded.tip(), loaded.utxo()));
  }

  @Test
  void encodeRejectsOutOfUint64AssetQuantity() {
    AssetId asset = new AssetId(fill(28, 0x44), new byte[] {0x5A});
    LedgerPoint tip = new LedgerPoint(200, fill(32, 0xCD));

    UtxoEntry tooLarge =
        new UtxoEntry(
            7000,
            Credential.keyHash(fill(28, 0x55)),
            new MultiAsset(Map.of(asset, BigInteger.ONE.shiftLeft(64))));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerSnapshot.encode(tip, Map.of(in(0x0D), tooLarge)));

    UtxoEntry negative =
        new UtxoEntry(
            7000,
            Credential.keyHash(fill(28, 0x55)),
            new MultiAsset(Map.of(asset, BigInteger.valueOf(-1))));
    assertThrows(
        IllegalArgumentException.class,
        () -> LedgerSnapshot.encode(tip, Map.of(in(0x0D), negative)));
  }

  @Test
  void roundTripsOutputDatumHashAndInlineDatum() {
    Credential cred = Credential.scriptHash(fill(28, 0x71));
    WitnessSet.PlutusScript refScript =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3,
            new byte[] {0x01, 0x01, 0x00, 0x24, (byte) 0x80, 0x01});
    Transaction.Output.OutputDatum datumHash =
        new Transaction.Output.OutputDatum(fill(32, 0x81), null);
    Transaction.Output.OutputDatum inlineDatum =
        new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0xd8, 0x79, (byte) 0x80});

    UtxoEntry withHash = new UtxoEntry(2_000_000, cred, null, MultiAsset.EMPTY, null, datumHash);
    UtxoEntry withInlineAndRef =
        new UtxoEntry(3_000_000, cred, null, MultiAsset.EMPTY, refScript, inlineDatum);

    LedgerPoint tip = new LedgerPoint(500, fill(32, 0xDD));
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(in(0x41), withHash, in(0x42), withInlineAndRef);
    byte[] encoded = LedgerSnapshot.encode(tip, utxo);
    LedgerSnapshot.Loaded loaded = LedgerSnapshot.decode(encoded);

    assertEquals(withHash, loaded.utxo().get(in(0x41)));
    assertArrayEquals(fill(32, 0x81), loaded.utxo().get(in(0x41)).datum().hash());
    UtxoEntry loadedInline = loaded.utxo().get(in(0x42));
    assertEquals(inlineDatum, loadedInline.datum());
    assertArrayEquals(new byte[] {(byte) 0xd8, 0x79, (byte) 0x80}, loadedInline.datum().inline());
    assertEquals(refScript.language(), loadedInline.referenceScript().language());
    assertArrayEquals(refScript.cbor(), loadedInline.referenceScript().cbor());
    assertArrayEquals(refScript.scriptHash(), loadedInline.referenceScriptHash());
    assertArrayEquals(encoded, LedgerSnapshot.encode(loaded.tip(), loaded.utxo()));
  }

  // AD84: decode enforces the same uint64 range as encode; an out-of-range quantity fails closed.
  @Test
  void ad84_outOfRangeAssetQuantityIsRefusedOnDecode() {
    AssetId asset = new AssetId(fill(28, 0x44), new byte[] {0x5A});
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        in(0x0D),
        new UtxoEntry(
            7000,
            Credential.keyHash(fill(28, 0x55)),
            new MultiAsset(Map.of(asset, BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)))));
    byte[] good = LedgerSnapshot.encode(new LedgerPoint(200, fill(32, 0xCD)), utxo);
    // (+) the max Word64 still loads.
    assertEquals(1, LedgerSnapshot.decode(good).utxo().size());
    // (-) splice 1b ffffffffffffffff -> 20 (CBOR -1): the reader yields a negative BigInteger
    // (a bignum tag is not read by readBigInteger at all), which encode would have refused.
    byte[] needle = new byte[9];
    needle[0] = 0x1b;
    Arrays.fill(needle, 1, 9, (byte) 0xff);
    int at = -1;
    for (int i = 0; i + 9 <= good.length && at < 0; i++) {
      if (Arrays.equals(Arrays.copyOfRange(good, i, i + 9), needle)) {
        at = i;
      }
    }
    assertTrue(at >= 0);
    byte[] big = new byte[] {0x20};
    byte[] evil = new byte[good.length - 9 + big.length];
    System.arraycopy(good, 0, evil, 0, at);
    System.arraycopy(big, 0, evil, at, big.length);
    System.arraycopy(good, at + 9, evil, at + big.length, good.length - at - 9);
    assertThrows(IllegalStateException.class, () -> LedgerSnapshot.decode(evil));
  }
}
