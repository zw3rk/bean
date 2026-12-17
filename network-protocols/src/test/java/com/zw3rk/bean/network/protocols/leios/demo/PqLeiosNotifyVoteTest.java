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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LeiosNotify vote messages carrying FN-DSA-512 signature objects decode
 * context-freely (the 48-byte BLS form and its compression flag are unchanged);
 * verification stays with the gated verifier.
 */
final class PqLeiosNotifyVoteTest {

  private static byte[] seed32(byte fill) {
    byte[] seed = new byte[32];
    java.util.Arrays.fill(seed, fill);
    return seed;
  }

  @Test
  void pqVoteRoundTripsThroughTheWireCodec() {
    byte[] rbHash = seed32((byte) 0x41);
    byte[] sigObj =
        PqSignatures.signObject(PqAlgId.FN_DSA_512, seed32((byte) 0x42), rbHash);
    DemoLeiosNotify.Votes votes =
        new DemoLeiosNotify.Votes(List.of(new DemoLeiosNotify.Vote(rbHash, 7, sigObj)));
    DemoLeiosNotify decoded =
        DemoLeiosNotify.decode(votes.encode(LeiosResourceLimits.WireGeneration.W36));
    DemoLeiosNotify.Votes roundTripped =
        assertInstanceOf(DemoLeiosNotify.Votes.class, decoded);
    assertEquals(1, roundTripped.votes().size());
    assertArrayEquals(rbHash, roundTripped.votes().get(0).rbHash());
    assertEquals(7, roundTripped.votes().get(0).voterId());
    assertArrayEquals(sigObj, roundTripped.votes().get(0).signature());
  }

  @Test
  void classicalCompressedBlsVoteStillDecodes() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80; // compressed-point flag, as a real BLS signature carries
    DemoLeiosNotify.Votes votes =
        new DemoLeiosNotify.Votes(
            List.of(new DemoLeiosNotify.Vote(seed32((byte) 0x43), 3, sig)));
    DemoLeiosNotify decoded =
        DemoLeiosNotify.decode(votes.encode(LeiosResourceLimits.WireGeneration.W36));
    DemoLeiosNotify.Votes roundTripped =
        assertInstanceOf(DemoLeiosNotify.Votes.class, decoded);
    assertArrayEquals(sig, roundTripped.votes().get(0).signature());
  }

  @Test
  void garbageSizedSignatureIsStillRefused() {
    DemoLeiosNotify.Votes votes =
        new DemoLeiosNotify.Votes(
            List.of(new DemoLeiosNotify.Vote(seed32((byte) 0x44), 3, new byte[47])));
    byte[] wire = votes.encode(LeiosResourceLimits.WireGeneration.W36);
    assertThrows(
        RuntimeException.class,
        () -> DemoLeiosNotify.decode(wire, LeiosResourceLimits.WireGeneration.W36));
  }

  @Test
  void uncompressedBlsSignatureIsStillRefused() {
    DemoLeiosNotify.Votes votes =
        new DemoLeiosNotify.Votes(
            List.of(new DemoLeiosNotify.Vote(seed32((byte) 0x45), 3, new byte[48])));
    byte[] wire = votes.encode(LeiosResourceLimits.WireGeneration.W36);
    assertThrows(
        LeiosVoteUncompressedSignatureException.class,
        () -> DemoLeiosNotify.decode(wire, LeiosResourceLimits.WireGeneration.W36));
  }
}
