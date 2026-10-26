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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** Praos nonce arithmetic and CBOR, checked against direct Blake2b-256. */
final class NonceTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] concat(byte[] x, byte[] y) {
    byte[] out = new byte[x.length + y.length];
    System.arraycopy(x, 0, out, 0, x.length);
    System.arraycopy(y, 0, out, x.length, y.length);
    return out;
  }

  @Test
  void combineIsBlake2bOfConcatenation() {
    byte[] a = filled(32, 0x11);
    byte[] b = filled(32, 0x22);
    Nonce result = new Nonce(a).combine(new Nonce(b));
    assertArrayEquals(Blake2b.hash256(concat(a, b)), result.value());
  }

  @Test
  void neutralIsTheIdentity() {
    Nonce n = new Nonce(filled(32, 0x11));
    assertEquals(n, n.combine(Nonce.NEUTRAL));
    assertEquals(n, Nonce.NEUTRAL.combine(n));
    assertTrue(Nonce.NEUTRAL.combine(Nonce.NEUTRAL).isNeutral());
  }

  @Test
  void fromVrfOutputDoubleHashesWithNPrefix() {
    byte[] output = filled(64, 0x07); // draft-03 VRF output is 64 bytes
    Nonce eta = Nonce.fromVrfOutput(output);
    byte[] expected = Blake2b.hash256(Blake2b.hash256(concat(new byte[] {0x4E}, output)));
    assertArrayEquals(expected, eta.value(), "Nonce(Blake2b256(Blake2b256(\"N\" ‖ output)))");
  }

  @Test
  void decodesNeutralAndValueForms() {
    byte[] neutral = new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
    assertTrue(Nonce.decode(new CborReader(MemorySegment.ofArray(neutral))).isNeutral());

    byte[] hash = filled(32, 0xAB);
    byte[] value = new CborWriter().writeArrayHeader(2).writeUInt(1).writeBytes(hash).toByteArray();
    assertArrayEquals(hash, Nonce.decode(new CborReader(MemorySegment.ofArray(value))).value());

    byte[] indefNeutral = new byte[] {(byte) 0x9f, 0x00, (byte) 0xff};
    assertTrue(Nonce.decode(new CborReader(MemorySegment.ofArray(indefNeutral))).isNeutral());

    byte[] indefValue =
        concat(concat(new byte[] {(byte) 0x9f, 0x01, 0x58, 0x20}, hash), new byte[] {(byte) 0xff});
    assertArrayEquals(
        hash, Nonce.decode(new CborReader(MemorySegment.ofArray(indefValue))).value());
  }

  @Test
  void decodeRejectsMismatchedArityUnknownTagAndWrongHashWidth() {
    byte[] hash32 = filled(32, 0xAB);
    byte[] neutralWithExtra =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(hash32).toByteArray();
    assertThrows(
        IllegalArgumentException.class,
        () -> Nonce.decode(new CborReader(MemorySegment.ofArray(neutralWithExtra))));

    byte[] valueArity1 = new CborWriter().writeArrayHeader(1).writeUInt(1).toByteArray();
    assertThrows(
        IllegalArgumentException.class,
        () -> Nonce.decode(new CborReader(MemorySegment.ofArray(valueArity1))));

    byte[] unknownTag =
        new CborWriter().writeArrayHeader(2).writeUInt(2).writeBytes(hash32).toByteArray();
    assertThrows(
        IllegalArgumentException.class,
        () -> Nonce.decode(new CborReader(MemorySegment.ofArray(unknownTag))));

    for (int badLen : new int[] {0, 31, 33}) {
      byte[] badWidth =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(1)
              .writeBytes(filled(badLen, 0xAB))
              .toByteArray();
      assertThrows(
          IllegalArgumentException.class,
          () -> Nonce.decode(new CborReader(MemorySegment.ofArray(badWidth))));
    }
  }

  @Test
  void praosNoncesEvolveWithAbsorbsTheVrfOutputIntoEvolving() {
    Nonce evolving = new Nonce(filled(32, 0x01));
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x02)),
            evolving,
            new Nonce(filled(32, 0x03)),
            new Nonce(filled(32, 0x04)),
            new Nonce(filled(32, 0x05)));
    byte[] output = filled(64, 0x07);

    PraosNonces evolved = nonces.evolveWith(output);
    assertEquals(evolving.combine(Nonce.fromVrfOutput(output)), evolved.evolving());
    assertEquals(nonces.epoch(), evolved.epoch(), "only the evolving nonce changes");
    assertEquals(nonces.candidate(), evolved.candidate());
  }

  @Test
  void praosNoncesNextEpochNonceCombinesCandidateAndLastEpochBlock() {
    Nonce candidate = new Nonce(filled(32, 0x04));
    Nonce lastEpochBlock = new Nonce(filled(32, 0x08));
    PraosNonces nonces =
        new PraosNonces(Nonce.NEUTRAL, Nonce.NEUTRAL, candidate, Nonce.NEUTRAL, lastEpochBlock);
    assertEquals(candidate.combine(lastEpochBlock), nonces.nextEpochNonce());
  }

  @Test
  void applyBlockTracksThenFreezesTheCandidateAndUpdatesLab() {
    Nonce evolving = new Nonce(filled(32, 0x01));
    Nonce candidate = new Nonce(filled(32, 0x03));
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x02)),
            evolving,
            candidate,
            new Nonce(filled(32, 0x04)),
            new Nonce(filled(32, 0x05)));
    byte[] output = filled(64, 0x07);
    Nonce header = new Nonce(filled(32, 0x09));
    Nonce evolved = evolving.combine(Nonce.fromVrfOutput(output));

    // Before the stabilisation window (slot + window < firstSlotNextEpoch): candidate tracks
    // evolving.
    PraosNonces tracking = nonces.applyBlock(output, header, 100, 1000, 200); // 100 + 200 < 1000
    assertEquals(evolved, tracking.evolving());
    assertEquals(
        evolved, tracking.candidate(), "candidate tracks evolving before the freeze window");
    assertEquals(header, tracking.lab(), "lab becomes the applied block's header nonce");

    // Inside the window (slot + window >= firstSlotNextEpoch): the candidate freezes at its old
    // value.
    PraosNonces frozen = nonces.applyBlock(output, header, 900, 1000, 200); // 900 + 200 >= 1000
    assertEquals(evolved, frozen.evolving(), "evolving still advances");
    assertEquals(candidate, frozen.candidate(), "candidate is frozen once inside the window");
    assertEquals(header, frozen.lab());
  }

  @Test
  void tickEpochSeedsTheNextEpochAndAdvancesLastEpochBlock() {
    Nonce candidate = new Nonce(filled(32, 0x04));
    Nonce lab = new Nonce(filled(32, 0x06));
    Nonce lastEpochBlock = new Nonce(filled(32, 0x08));
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x02)),
            new Nonce(filled(32, 0x01)),
            candidate,
            lab,
            lastEpochBlock);

    PraosNonces ticked = nonces.tickEpoch();
    assertEquals(
        candidate.combine(lastEpochBlock),
        ticked.epoch(),
        "new epoch nonce = candidate ⭒ lastEpochBlock");
    assertEquals(lab, ticked.lastEpochBlock(), "lastEpochBlock advances to the last applied block");
    assertEquals(candidate, ticked.candidate(), "the candidate carries over the boundary");
  }
}
