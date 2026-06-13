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

  @Test
  void rejectsThresholdLargerThanSubScriptCount() {
    // script_n_of_k = (3, n, [* native_script]); n must lie in [0, #scripts]. An n that exceeds
    // the sub-script count can never be satisfied (and an under-zero n, via a wrapped uint, would
    // be trivially satisfied) — a malformed threshold must fail loudly at decode, not silently
    // accept or reject every witness set.
    byte[] threeOfOne =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(3) // n_of_k
            .writeUInt(3) // require 3 ...
            .writeArrayHeader(1) // ... of only one sub-script
            .writeArrayHeader(2)
            .writeUInt(0) // a single signature
            .writeBytes(keyHash(0x07))
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> NativeScript.decode(threeOfOne));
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
