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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Native (timelock/multisig) script decoding, evaluation, and hashing. */
final class NativeScriptTest {

  private static byte[] keyHash(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return h;
  }

  private static Set<String> signers(byte[]... hashes) {
    return Arrays.stream(hashes)
        .map(HexFormat.of()::formatHex)
        .collect(java.util.stream.Collectors.toSet());
  }

  private static final OptionalLong NONE = OptionalLong.empty();

  @Test
  void signatureSatisfiedOnlyByPresentSigner() {
    NativeScript sig = new NativeScript.Signature(keyHash(0xAA));
    assertTrue(sig.satisfied(signers(keyHash(0xAA)), NONE, NONE));
    assertFalse(sig.satisfied(signers(keyHash(0xBB)), NONE, NONE));
    assertFalse(sig.satisfied(Set.of(), NONE, NONE));
  }

  @Test
  void allRequiresEverySubScript() {
    NativeScript all =
        new NativeScript.All(
            List.of(
                new NativeScript.Signature(keyHash(0x01)),
                new NativeScript.Signature(keyHash(0x02))));
    assertTrue(all.satisfied(signers(keyHash(0x01), keyHash(0x02)), NONE, NONE));
    assertFalse(all.satisfied(signers(keyHash(0x01)), NONE, NONE), "missing one signer");
  }

  @Test
  void anyRequiresOneSubScript() {
    NativeScript any =
        new NativeScript.Any(
            List.of(
                new NativeScript.Signature(keyHash(0x01)),
                new NativeScript.Signature(keyHash(0x02))));
    assertTrue(any.satisfied(signers(keyHash(0x02)), NONE, NONE));
    assertFalse(any.satisfied(signers(keyHash(0x09)), NONE, NONE));
  }

  @Test
  void mOfRequiresAtLeastM() {
    NativeScript twoOfThree =
        new NativeScript.MOf(
            2,
            List.of(
                new NativeScript.Signature(keyHash(0x01)),
                new NativeScript.Signature(keyHash(0x02)),
                new NativeScript.Signature(keyHash(0x03))));
    assertTrue(twoOfThree.satisfied(signers(keyHash(0x01), keyHash(0x03)), NONE, NONE));
    assertFalse(twoOfThree.satisfied(signers(keyHash(0x01)), NONE, NONE), "only one of three");
  }

  @Test
  void invalidBeforeNeedsTightValidityStart() {
    NativeScript lock = new NativeScript.InvalidBefore(100); // requires tx start >= 100
    assertTrue(lock.satisfied(Set.of(), OptionalLong.of(100), NONE));
    assertTrue(lock.satisfied(Set.of(), OptionalLong.of(150), NONE));
    assertFalse(lock.satisfied(Set.of(), OptionalLong.of(99), NONE), "start before lock");
    assertFalse(lock.satisfied(Set.of(), NONE, NONE), "no validity start => cannot prove");
  }

  @Test
  void invalidHereafterNeedsTightValidityEnd() {
    NativeScript lock = new NativeScript.InvalidHereafter(200); // requires tx end <= 200
    assertTrue(lock.satisfied(Set.of(), NONE, OptionalLong.of(200)));
    assertTrue(lock.satisfied(Set.of(), NONE, OptionalLong.of(150)));
    assertFalse(lock.satisfied(Set.of(), NONE, OptionalLong.of(201)), "end after lock");
    assertFalse(lock.satisfied(Set.of(), NONE, NONE), "no validity end => cannot prove");
  }

  @Test
  void decodesNestedScriptAndEvaluates() {
    byte[] signer = keyHash(0x07);
    // script_all = [1, [ [0, signer], [5, 300] ]]  (a signature AND an invalid_hereafter)
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // all
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(0) // signature
            .writeBytes(signer)
            .writeArrayHeader(2)
            .writeUInt(5) // invalid_hereafter
            .writeUInt(300)
            .toByteArray();

    NativeScript script = NativeScript.decode(cbor);
    NativeScript.All all = assertInstanceOf(NativeScript.All.class, script);
    assertEquals(2, all.scripts().size());

    assertTrue(
        script.satisfied(signers(signer), NONE, OptionalLong.of(250)), "signed and within ttl");
    assertFalse(script.satisfied(signers(signer), NONE, OptionalLong.of(301)), "past ttl");
    assertFalse(script.satisfied(Set.of(), NONE, OptionalLong.of(250)), "not signed");
  }

  // script_n_of_k = (3, n : int64, [* native_script]). `n` is a SIGNED 64-bit value (conway.cddl
  // int64; cardano-ledger `RequireMOf !Int` via decodeInt), carried verbatim and compared at
  // evaluation (`m <= satisfiedCount`) — never range-checked or narrowed at decode. The old decoder
  // read `(int) r.readUInt()`, so a hostile threshold ≥ 2^32 aliased down into the satisfiable
  // range: a multisig that can never validate would validate (accept-invalid, C-CRIT-01-adjacent).

  @Test
  void hugeThresholdIsUnsatisfiableNotAliasedDown() {
    // (3, 0x1_0000_0001, [ (0, signer) ]). The threshold 4294967297 truncates to `(int) 1` under
    // the old cast, so a 1-of-1 that the present signer satisfies — accept-invalid. Read as the full
    // int64 it exceeds the single sub-script, so the script is UNSATISFIABLE.
    byte[] signer = keyHash(0x07);
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3) // n_of_k
            .writeUInt(0x1_0000_0001L) // require 4294967297 ...
            .writeArrayHeader(1) // ... of a single sub-script
            .writeArrayHeader(2)
            .writeUInt(0) // signature
            .writeBytes(signer)
            .toByteArray();

    NativeScript script = NativeScript.decode(cbor); // must NOT throw — decode is faithful
    NativeScript.MOf mOf = assertInstanceOf(NativeScript.MOf.class, script);
    assertEquals(0x1_0000_0001L, mOf.required(), "threshold preserved as a full int64, not aliased");
    assertFalse(
        script.satisfied(signers(signer), NONE, NONE),
        "threshold 4294967297 of 1 can never be satisfied");
  }

  @Test
  void nestedHugeThresholdSubScriptIsToleratedWhenASiblingSatisfies() {
    // Guards against a decode-reject regression (reject-valid). An outer 1-of-2 whose first sub is
    // the huge-threshold (hence unsatisfiable) n_of_k and whose second sub is a satisfiable
    // signature MUST still validate via the sibling — cardano-ledger decodes the inner script and
    // lets it fail rather than rejecting the whole witness set. A decoder that rejected `n > #subs`
    // at decode (or threw on the widened value) would abort the entire tx here.
    byte[] sig1 = keyHash(0x11);
    byte[] sig2 = keyHash(0x22);
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3) // outer n_of_k
            .writeUInt(1) // require 1 ...
            .writeArrayHeader(2) // ... of two sub-scripts
            // sub 0: the unsatisfiable huge-threshold inner n_of_k (4294967297-of-1)
            .writeArrayHeader(3)
            .writeUInt(3)
            .writeUInt(0x1_0000_0001L)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(sig1)
            // sub 1: a plain, satisfiable signature
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(sig2)
            .toByteArray();

    NativeScript script = NativeScript.decode(cbor); // must NOT throw
    assertInstanceOf(NativeScript.MOf.class, script);
    // Only the sibling signer is present: the inner huge-threshold script is unsatisfiable, but the
    // outer 1-of-2 is still satisfied by the sibling.
    assertTrue(
        script.satisfied(signers(sig2), NONE, NONE),
        "outer 1-of-2 satisfied by the sibling signature");
    assertFalse(
        script.satisfied(signers(sig1), NONE, NONE),
        "the huge-threshold inner script alone cannot satisfy the outer");
  }

  @Test
  void legalThresholdDecodesAndEvaluatesFromCbor() {
    // A real 2-of-3, exercised through the decoder: satisfied by 2 signers, not by 1.
    byte[] a = keyHash(0x01);
    byte[] b = keyHash(0x02);
    byte[] c = keyHash(0x03);
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3) // n_of_k
            .writeUInt(2) // require 2 ...
            .writeArrayHeader(3) // ... of three
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(a)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(b)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(c)
            .toByteArray();

    NativeScript script = NativeScript.decode(cbor);
    assertEquals(2L, assertInstanceOf(NativeScript.MOf.class, script).required());
    assertTrue(script.satisfied(signers(a, c), NONE, NONE), "two of three");
    assertFalse(script.satisfied(signers(a), NONE, NONE), "only one of three");
  }

  @Test
  void maxBoundInvalidHereafterMustSatisfyANormalTtl() {
    // The MOf threshold three lines above this in NativeScriptDecoder is read with readInt(), which
    // rejects a magnitude >= 2^63 (see thresholdBeyondSignedRangeIsRejectedAtDecode). The timelock
    // slots are read with readUInt(), which has NO such guard — so 0xFFFF_FFFF_FFFF_FFFF decodes to
    // -1L and every comparison against it inverts.
    //
    // cardano-ledger: SlotNo is Word64 and `RequireTimeExpire lockExp -> txExp `ltePosInfty` lockExp`
    // is `txExp <= lockExp`, i.e. 1000 <= 18446744073709551615 => SATISFIED. The network mines the
    // spending transaction. bean computes 1000 <= -1 => not satisfied => FailingNativeScripts, and
    // rejects a block every other node accepted.
    //
    // The slot is a SCRIPT-AUTHORED CONSTANT, not a chain-derived value: nothing has to reach slot
    // 2^63: an attacker writes the number into a script for the cost of two transactions.
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(5) // invalid_hereafter
            .writeUInt(0xFFFF_FFFF_FFFF_FFFFL) // Word64 maxBound — legal on the wire
            .toByteArray();
    NativeScript script = NativeScript.decode(cbor);
    assertTrue(
        script.satisfied(Set.of(), NONE, OptionalLong.of(1000)),
        "a ttl of 1000 is before a maxBound invalid_hereafter — cardano-ledger satisfies this");
  }

  @Test
  void maxBoundInvalidBeforeMustNotBeTriviallySatisfied() {
    // The mirror image, in the accept-invalid direction. `RequireTimeStart lockStart ->
    // lockStart `lteNegInfty` txStart` is `lockStart <= txStart`: 2^63 <= 1000 is FALSE in Word64,
    // so cardano-ledger refuses. bean sign-flips lockStart to Long.MIN_VALUE and satisfies it.
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(4) // invalid_before
            .writeUInt(0x8000_0000_0000_0000L) // 2^63
            .toByteArray();
    NativeScript script = NativeScript.decode(cbor);
    assertFalse(
        script.satisfied(Set.of(), OptionalLong.of(1000), NONE),
        "a start of 1000 is before a 2^63 invalid_before — cardano-ledger refuses this");
  }

  @Test
  void thresholdBeyondSignedRangeIsRejectedAtDecode() {
    // A threshold ≥ 2^63 does not fit cardano-ledger's `Int` (decodeInt overflows), so cardano
    // fails the decode — bean must too (matching that rejection), not silently narrow it. Under the
    // old `(int) r.readUInt()` cast 0x8000_0000_0000_0000 aliased to 0, an always-satisfied
    // 0-of-N (accept-invalid); readInt rejects the whole item instead.
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3) // n_of_k
            .writeUInt(0x8000_0000_0000_0000L) // 2^63 — outside signed int64
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyHash(0x07))
            .toByteArray();
    assertThrows(CborException.class, () -> NativeScript.decode(cbor));
  }

  @Test
  void negativeThresholdIsTriviallySatisfied() {
    // conway.cddl `n : int64` admits a negative threshold (CBOR major type 1). cardano-ledger
    // evalTimelock computes `m <= satisfiedCount`, so a negative `m` is trivially satisfied — even
    // with no signers. bean must match (rejecting it, as the old major-0-only readUInt would, is
    // reject-valid).
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3) // n_of_k
            .writeInt(-1) // require -1 (trivially satisfied)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyHash(0x07))
            .toByteArray();

    NativeScript script = NativeScript.decode(cbor);
    assertEquals(-1L, assertInstanceOf(NativeScript.MOf.class, script).required());
    assertTrue(
        script.satisfied(Set.of(), NONE, NONE), "a negative threshold is trivially satisfied");
  }

  @Test
  void decodesAndEvaluatesADeeplyNestedScriptWithoutStackOverflow() {
    // CBOR-DEPTH: a native script nested far deeper than the JVM call stack can recurse — but well
    // within a transaction (cardano-ledger imposes no nesting limit, only maxTxSize). The recursive
    // decoder StackOverflowed here (an Error that escaped the mempool/follower
    // catch(RuntimeException)
    // and could kill the node), and so did the recursive evaluator. Both must now handle it.
    // 20 000 nested script_all wrappers (~60 KiB) is far past any safe recursion depth.
    int depth = 20_000;
    byte[] signer = keyHash(0x07);
    CborWriter w = new CborWriter();
    for (int i = 0; i < depth; i++) {
      w.writeArrayHeader(2).writeUInt(1).writeArrayHeader(1); // script_all = [1, [ <next> ]]
    }
    w.writeArrayHeader(2).writeUInt(0).writeBytes(signer); // innermost: [0, signer]
    byte[] cbor = w.toByteArray();

    NativeScript script = NativeScript.decode(cbor); // must not StackOverflow
    assertInstanceOf(NativeScript.All.class, script);
    // The single deeply-buried signature gates the whole chain: satisfied iff that signer is
    // present.
    assertTrue(script.satisfied(signers(signer), NONE, NONE), "all-chain satisfied when signed");
    assertFalse(
        script.satisfied(signers(keyHash(0x08)), NONE, NONE), "not satisfied without signer");
  }

  @Test
  void hashIsTwentyEightBytesAndTagSensitive() {
    byte[] cbor =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(keyHash(0x07)).toByteArray();
    byte[] hash = NativeScript.hashOf(cbor);
    assertEquals(28, hash.length);
    // The 0x00 native tag must participate: hashing the bare cbor differs.
    assertFalse(
        Arrays.equals(hash, com.zw3rk.bean.crypto.Blake2b.hash224(cbor)),
        "the native-script tag byte must affect the hash");
  }
}
