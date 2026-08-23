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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Byron OBFT block-signature verification (genesis-sync M8.5) on real preprod Byron blocks: the
 * delegate's Ed25519 signature over the reconstructed to-sign verifies (heavyweight delegation),
 * and a wrong protocol magic — which changes the {@code SignBlock} sign-tag — is rejected. The
 * genesis EBB carries no block signature and verifies trivially. preprod's protocol magic is 1.
 *
 * <p>The delegation-binding cases pin the part of audit item A-MED-11 that needs no ledger
 * delegation map: the verifier used to <em>discard</em> the header's own genesis-key field and take
 * the issuer from the certificate the block carries, so a header naming one genesis key while
 * carrying another key's certificate verified and was then attributed to the certificate's issuer
 * in the slot-leader check; and the certificate's {@code delegationEpoch} was never compared with
 * the block's epoch. On all four real fixtures the header field and the certificate issuer are the
 * same 64-byte extended key and the certificate epoch equals the block epoch, so the corrected
 * verifier still accepts every real block — the mutations below are what it must now reject.
 */
final class ByronObftTest {

  private static final long PREPROD_MAGIC = 1;

  private static byte[] block(int i) throws IOException {
    try (InputStream in =
        ByronObftTest.class.getResourceAsStream("/byron/preprod-byron-block-" + i + ".cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: block " + i);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void verifiesRealMainBlockDelegateSignatures() throws IOException {
    for (int i = 1; i <= 4; i++) {
      assertTrue(
          ByronObft.verifyBlockSignature(block(i), PREPROD_MAGIC).isValid(),
          "main block " + i + " delegate signature must verify");
    }
  }

  @Test
  void treatsTheEbbAsUnsigned() throws IOException {
    assertTrue(
        ByronObft.verifyBlockSignature(block(0), PREPROD_MAGIC).isValid(),
        "the genesis EBB has no block signature (deterministic boundary block)");
  }

  @Test
  void rejectsAWrongProtocolMagic() throws IOException {
    // BEAN-AR-20260818-27 refined this from InvalidSignature to WrongProtocolMagic. The rejection
    // itself is unchanged and is still what this test exists to pin — only its attribution moved,
    // and it moved to the correct one.
    //
    // Before, the block was rejected as a side effect: the magic feeds the SignBlock tag, so a
    // caller-supplied mismatch produced a different signed message and the signature failed. bean
    // read the header's OWN magic field and discarded it, so it never actually compared networks —
    // it just happened to fail for an adjacent reason. Upstream compares explicitly, first thing in
    // Block/Validation.hs `updateBlock` (ChainValidationProtocolMagicMismatch), because the magic is
    // not covered by the signature and "the cryptography verified" therefore says nothing about
    // which network a block belongs to.
    assertInstanceOf(
        ByronObft.ObftResult.WrongProtocolMagic.class,
        ByronObft.verifyBlockSignature(block(1), 2),
        "a block whose header magic is not this network's must be rejected AS a magic mismatch,"
            + " not incidentally as a bad signature");
  }

  // The 7 preprod Byron genesis delegate key hashes (bootStakeholders), sorted ascending — the
  // round-robin schedule indexes this list. From preprod byron-genesis.json.
  private static final List<String> PREPROD_GENESIS_KEY_HASHES =
      List.of(
          "05d1c10e4bf3cdd4de54712531c53be75a1609b25f396ffbbe5becf1",
          "3bf1193b19be416283b8c0516d2f8b80939ffccb1c9b05946f54c83a",
          "7bdd769bd872e8e6336c23f1e566c19a96e72137174b891fad9f4b99",
          "9ddc1e29c59df0ddd9347fe8b8a736d247f286414684eddc02885348",
          "a118c0d2737c8a77c0d982a0d299bc42614cea4e0c23614ba24a05ca",
          "b0b2df3c9cf4dfe2ae04409913b3c3125509acbbfa0722449570aaeb",
          "e0a65f21229e44c2bf6eec5b14e2775003b674ae53de18d22814346a");

  private static final long PREPROD_BYRON_SLOTS_PER_EPOCH = 21_600; // 10·k (k=2160)

  private static List<byte[]> sortedGenesisKeyHashes() {
    List<byte[]> hashes = new ArrayList<>();
    for (String h : PREPROD_GENESIS_KEY_HASHES) {
      hashes.add(HexFormat.of().parseHex(h));
    }
    return hashes; // already sorted ascending
  }

  @Test
  void verifiesFullObftAgainstTheGenesisDelegates() throws IOException {
    List<byte[]> genesis = sortedGenesisKeyHashes();
    // EBB: deterministic boundary block, no leader signature.
    assertTrue(
        ByronObft.verify(block(0), PREPROD_MAGIC, genesis, PREPROD_BYRON_SLOTS_PER_EPOCH)
            .isValid());
    // Main blocks: delegate sig + cert + issuer is the round-robin slot leader, all verify.
    for (int i = 1; i <= 4; i++) {
      assertTrue(
          ByronObft.verify(block(i), PREPROD_MAGIC, genesis, PREPROD_BYRON_SLOTS_PER_EPOCH)
              .isValid(),
          "full OBFT (sig + cert + genesis membership + slot leader) must hold for main block "
              + i);
    }
  }

  @Test
  void rejectsWhenTheIssuerIsNotTheSlotLeader() throws IOException {
    // The genesis key hashes must be in canonical (sorted) order — the round-robin indexes them.
    // A wrong order makes the issuer no longer match the slot's computed leader.
    List<byte[]> reversed = new ArrayList<>(sortedGenesisKeyHashes());
    Collections.reverse(reversed);
    assertInstanceOf(
        ByronObft.ObftResult.NotSlotLeader.class,
        ByronObft.verify(block(1), PREPROD_MAGIC, reversed, PREPROD_BYRON_SLOTS_PER_EPOCH),
        "a block whose issuer is not the slot's round-robin leader must be rejected");
  }

  // ── delegation binding (A-MED-11) ─────────────────────────────────────────

  /**
   * The 64-byte extended keys of a fixture's consensus data: {@code [0]} the genesis key named by
   * the header itself, {@code [1]} the issuer of the carried certificate, {@code [2]} the delegate.
   * On a real block {@code [0]} and {@code [1]} are equal, which is exactly why taking the issuer
   * from the certificate went unnoticed.
   */
  private static byte[][] consensusKeys(byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader(); // [tag, block]
    assertEquals(1, r.readUInt(), "fixture must be a main block");
    CborReader ir = new CborReader(MemorySegment.ofArray(bytes(r.readRawItem())));
    ir.readArrayHeader(); // [header, body, extra]
    CborReader hr = new CborReader(MemorySegment.ofArray(bytes(ir.readRawItem())));
    hr.readArrayHeader(); // [magic, prev, proof, consensus, extra]
    hr.readUInt();
    hr.readRawItem(); // prev
    hr.readRawItem(); // proof
    CborReader cr = new CborReader(MemorySegment.ofArray(bytes(hr.readRawItem())));
    cr.readArrayHeader(); // consensusData = [slotid, genesisKey, difficulty, blocksig]
    cr.readRawItem(); // slotid
    byte[] headerGenesisKey = bytes(cr.readByteString());
    cr.readRawItem(); // difficulty
    cr.readArrayHeader(); // blocksig = [2, dlgsig]
    assertEquals(2, cr.readUInt(), "fixture must use heavyweight delegation");
    cr.readArrayHeader(); // dlgsig = [dlg, signature]
    cr.readArrayHeader(); // dlg = [epoch, issuer, delegate, certificate]
    cr.readUInt(); // delegationEpoch
    byte[] issuer = bytes(cr.readByteString());
    byte[] delegate = bytes(cr.readByteString());
    return new byte[][] {headerGenesisKey, issuer, delegate};
  }

  private static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  /** The offset of the {@code n}-th (0-based) occurrence of {@code needle} in {@code haystack}. */
  private static int occurrence(byte[] haystack, byte[] needle, int n) {
    int found = 0;
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      if (Arrays.equals(haystack, i, i + needle.length, needle, 0, needle.length)) {
        if (found == n) {
          return i;
        }
        found++;
      }
    }
    throw new IllegalStateException("occurrence " + n + " not found");
  }

  @Test
  void theHeaderGenesisKeyFieldIsTheCertificateIssuerOnRealBlocks() throws IOException {
    // The premise of the mutations below, and of the corrected verifier: the header's own field and
    // the certificate's issuer name the same genesis key, and the field precedes the certificate in
    // the encoded block (so its first occurrence is the header's).
    for (int i = 1; i <= 4; i++) {
      byte[] raw = block(i);
      byte[][] keys = consensusKeys(raw);
      assertEquals(64, keys[0].length, "a Byron extended public key is 64 bytes");
      assertArrayEquals(keys[0], keys[1], "block " + i + ": header genesis key == cert issuer");
      assertFalse(Arrays.equals(keys[0], keys[2]), "the delegate is a different key");
      assertTrue(
          occurrence(raw, keys[0], 0) < occurrence(raw, keys[0], 1),
          "the header field is encoded before the certificate's issuer");
    }
  }

  @Test
  void rejectsAHeaderWhoseGenesisKeyIsNotTheCertificateIssuer() throws IOException {
    byte[] raw = block(1);
    byte[][] keys = consensusKeys(raw);
    // Overwrite only the header's own field (the first occurrence) with the delegate's key. Every
    // signature in the block is untouched and still cryptographically valid; only the binding is
    // wrong — the header now claims a genesis key that issued no certificate here.
    byte[] mutated = raw.clone();
    System.arraycopy(keys[2], 0, mutated, occurrence(raw, keys[0], 0), keys[2].length);
    assertArrayEquals(
        keys[2], consensusKeys(mutated)[0], "the mutation must land on the header's field");
    assertArrayEquals(keys[1], consensusKeys(mutated)[1], "the certificate must be untouched");

    assertInstanceOf(
        ByronObft.ObftResult.InvalidDelegation.class,
        ByronObft.verifyBlockSignature(mutated, PREPROD_MAGIC),
        "a header/certificate genesis-key mismatch must be rejected, not attributed to the cert");
    assertInstanceOf(
        ByronObft.ObftResult.InvalidDelegation.class,
        ByronObft.verify(
            mutated, PREPROD_MAGIC, sortedGenesisKeyHashes(), PREPROD_BYRON_SLOTS_PER_EPOCH),
        "the full check must reject the mismatch before the slot-leader attribution");
  }

  @Test
  void rejectsACertificateDatedAfterTheBlockEpoch() throws IOException {
    byte[] raw = block(1);
    byte[][] keys = consensusKeys(raw);
    // dlg = [delegationEpoch, issuer, delegate, certificate]: the epoch is the CBOR uint
    // immediately
    // before the issuer's `58 40` byte-string header. The fixtures sit in epoch 0 with epoch-0
    // certificates, so 0x00 → 0x01 dates the certificate one epoch into the future.
    int issuerAt = occurrence(raw, keys[1], 1);
    assertEquals(0x58, raw[issuerAt - 2] & 0xFF, "issuer is a 64-byte CBOR byte string");
    assertEquals(0x40, raw[issuerAt - 1] & 0xFF, "issuer is a 64-byte CBOR byte string");
    assertEquals(0x00, raw[issuerAt - 3] & 0xFF, "the fixture's delegation epoch is 0");

    byte[] mutated = raw.clone();
    mutated[issuerAt - 3] = 0x01;
    assertInstanceOf(
        ByronObft.ObftResult.InvalidDelegation.class,
        ByronObft.verifyBlockSignature(mutated, PREPROD_MAGIC),
        "a certificate that takes effect after this block cannot authorize it");
  }

  @Test
  void rejectsAGenesisKeyFieldThatIsNotAnExtendedKey() throws IOException {
    byte[] raw = block(1);
    byte[][] keys = consensusKeys(raw);
    // Shorten the header's genesis-key field from 64 to 32 bytes (`58 40 …` → `58 20 …`). Every
    // enclosing item is an array, so no outer length needs fixing; the block still parses, and the
    // 32-byte-key extraction the verifier does must not read past the field.
    int at = occurrence(raw, keys[0], 0);
    byte[] mutated = new byte[raw.length - 32];
    System.arraycopy(raw, 0, mutated, 0, at + 32);
    System.arraycopy(raw, at + 64, mutated, at + 32, raw.length - at - 64);
    mutated[at - 1] = 0x20; // declared byte-string length 64 → 32

    assertInstanceOf(
        ByronObft.ObftResult.Malformed.class,
        ByronObft.verifyBlockSignature(mutated, PREPROD_MAGIC),
        "a genesis-key field that is not a 64-byte extended key is malformed, not an exception");
  }

  @Test
  void anIdentityMutationLeavesTheFixtureValid() throws IOException {
    // Guards the mutation machinery above: rewriting the header's field with its own value must not
    // change any verdict, so a rejection in those tests comes from the mutation, not the surgery.
    byte[] raw = block(1);
    byte[][] keys = consensusKeys(raw);
    byte[] rewritten = raw.clone();
    System.arraycopy(keys[0], 0, rewritten, occurrence(raw, keys[0], 0), keys[0].length);
    assertArrayEquals(raw, rewritten);
    assertTrue(
        ByronObft.verify(
                rewritten, PREPROD_MAGIC, sortedGenesisKeyHashes(), PREPROD_BYRON_SLOTS_PER_EPOCH)
            .isValid());
  }

  // ── round-robin index (unsigned Word64 reduction) ─────────────────────────

  /**
   * The leader index upstream would compute: the header's epoch and slot are unbounded CBOR uints,
   * cardano-ledger flattens them with wrapping {@code Word64} arithmetic ({@code toSlotNumber} /
   * {@code flattenEpochNumber}, cardano-ledger 9edd1c664054803348e5f9edfa13529e4e844284) and the
   * PBFT round-robin reduces that {@code Word64} — i.e. an <b>unsigned</b> reduction. Computed here
   * in {@link BigInteger} so the oracle shares no arithmetic with the code under test.
   */
  private static int upstreamLeaderIndex(long epoch, long slot, long slotsPerEpoch, int n) {
    BigInteger word64 = BigInteger.ONE.shiftLeft(64);
    BigInteger absSlot =
        new BigInteger(Long.toUnsignedString(epoch))
            .multiply(new BigInteger(Long.toUnsignedString(slotsPerEpoch)))
            .add(new BigInteger(Long.toUnsignedString(slot)))
            .mod(word64); // the Word64 wrap upstream performs silently
    return absSlot.mod(BigInteger.valueOf(n)).intValue();
  }

  @Test
  void theRoundRobinIndexReducesTheFlattenedSlotAsAnUnsignedWord64() {
    long spe = PREPROD_BYRON_SLOTS_PER_EPOCH;
    int n = 7;
    // (epoch, slotInEpoch) pairs whose flattened absolute slot has the high bit set — i.e. a Word64
    // ≥ 2^63, which reads as a NEGATIVE Java long. Byron never left epoch 208, so these are
    // hostile-header values, not chain history.
    long[][] cases = {
      {0x0004_0000_0000_0000L, 0}, // epoch·21600 wraps past 2^64
      {0x7FFF_FFFF_FFFF_FFFFL, 5},
      {0xFFFF_FFFF_FFFF_FFFFL, 0}, // the CBOR uint 2^64-1, decoded to -1L
      {0x0001_0000_0000_0000L, 0xFFFF_FFFF_FFFF_FFFFL},
    };
    boolean sawSignedDivergence = false;
    for (long[] c : cases) {
      long epoch = c[0];
      long slot = c[1];
      int expected = upstreamLeaderIndex(epoch, slot, spe, n);
      assertEquals(
          expected,
          ByronObft.leaderIndex(epoch, slot, spe, n),
          "leader index for epoch=" + Long.toUnsignedString(epoch));
      // The pre-fix implementation reduced the same bits with Math.floorMod, i.e. as a SIGNED long.
      int signed = Math.floorMod(epoch * spe + slot, n);
      sawSignedDivergence |= signed != expected;
    }
    assertTrue(
        sawSignedDivergence,
        "at least one case must expose the signed/unsigned split, or this test proves nothing");
  }

  @Test
  void theRoundRobinIndexAgreesWithTheSignedFormOnEveryRealByronSlot() {
    // Below 2^63 the two reductions coincide, so the fix cannot move a verdict on real history
    // (Byron ended at epoch 208). Sweep the whole Byron epoch range plus the epoch boundaries.
    long spe = PREPROD_BYRON_SLOTS_PER_EPOCH;
    for (int n = 1; n <= 9; n++) {
      for (long epoch = 0; epoch <= 208; epoch++) {
        for (long slot : new long[] {0, 1, spe / 2, spe - 1}) {
          assertEquals(
              Math.floorMod(epoch * spe + slot, n),
              ByronObft.leaderIndex(epoch, slot, spe, n),
              "epoch " + epoch + " slot " + slot + " n " + n);
        }
      }
    }
  }

  @org.junit.jupiter.api.Test
  void ar413MalformedHeaderCborIsMalformedNotAThrow() {
    // AR4-13: a truncated / non-Byron CBOR blob must map to Malformed, never throw past the caller
    // and kill the follow thread. A grab-bag of malformed inputs, each must be a clean verdict.
    byte[][] junk = {
      new byte[0],
      new byte[] {(byte) 0x82}, // array(2) header then EOF
      new byte[] {(byte) 0x82, 0x01}, // tag 1 then EOF (inner missing)
      new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff},
      new byte[] {(byte) 0x9f, (byte) 0x9f, (byte) 0x9f}, // nested indefinite, no break
    };
    for (byte[] b : junk) {
      org.junit.jupiter.api.Assertions.assertDoesNotThrow(
          () -> ByronObft.verify(b, PREPROD_MAGIC, java.util.List.of(new byte[28]), 21600),
          "malformed Byron header must not throw");
      org.junit.jupiter.api.Assertions.assertInstanceOf(
          ByronObft.ObftResult.Malformed.class,
          ByronObft.verify(b, PREPROD_MAGIC, java.util.List.of(new byte[28]), 21600),
          "malformed Byron header must be Malformed");
    }
  }
}
