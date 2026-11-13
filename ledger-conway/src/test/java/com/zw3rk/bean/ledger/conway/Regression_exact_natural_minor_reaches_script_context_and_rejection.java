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

import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.constr;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.i;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.iBig;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A {@code hard_fork_initiation} minor is a {@code Natural} below decoder version 12 (pinned
 * conway-1.22.1.0 {@code BaseTypes.hs:241}), so it can exceed {@code Word64}. Every path that
 * carries the decoded version must carry the exact integer: the Plutus V3 script context passes
 * upstream the true Natural, the {@code ProposalCantFollow} rejection encodes it as {@code
 * encodeInteger} does, and {@code pvCanFollow} compares it exactly. d4b2e4e06 saturated it to
 * {@code -1}, which a script saw as {@code I -1} (or a negative {@code I} in [2^63, 2^64)).
 */
final class Regression_exact_natural_minor_reaches_script_context_and_rejection {

  private static final BigInteger TWO = BigInteger.TWO;

  private static final BigInteger[] MINORS = {
    TWO.pow(32), TWO.pow(63), TWO.pow(64), TWO.pow(72), TWO.pow(64).subtract(BigInteger.ONE)
  };

  /** A lenient-decoded proposal whose hard fork is {@code 12.minor}, the minor as Natural CBOR. */
  private static GovAction.HardForkInitiation decodeHardFork(BigInteger minor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4).writeUInt(0).writeBytes(new byte[29]);
    w.writeArrayHeader(3).writeUInt(1).writeNull();
    w.writeArrayHeader(2).writeUInt(12).writeInteger(minor);
    w.writeArrayHeader(2).writeText("u").writeBytes(new byte[32]);
    Governance.ProposalProcedure p =
        Governance.decodeProposalProcedure(new CborReader(MemorySegment.ofArray(w.toByteArray())));
    return (GovAction.HardForkInitiation) p.action();
  }

  @Test
  void theScriptContextCarriesTheExactNaturalMinor() {
    for (BigInteger minor : MINORS) {
      Governance.ProtocolVersion pv = decodeHardFork(minor).protocolVersion();
      assertEquals(minor, pv.exactMinor());
      assertArrayEquals(
          constr(0, List.of(i(12), iBig(minor))),
          ScriptContextBuilder.protocolVersion(pv),
          "minor " + minor);
    }
    // the shapes d4b2e4e06 produced: I -1 for 2^64 and larger, a negative I in [2^63, 2^64)
    assertFalse(
        java.util.Arrays.equals(
            constr(0, List.of(i(12), i(-1))),
            ScriptContextBuilder.protocolVersion(decodeHardFork(TWO.pow(64)).protocolVersion())));
  }

  @Test
  void theLongViewNeverSaturates() {
    Governance.ProtocolVersion big = decodeHardFork(TWO.pow(64)).protocolVersion();
    assertThrows(ArithmeticException.class, big::minor);
    assertEquals(Long.MIN_VALUE, decodeHardFork(TWO.pow(63)).protocolVersion().minor());
    assertEquals(new Governance.ProtocolVersion(12, 7), decodeHardFork(BigInteger.valueOf(7)).protocolVersion());
  }

  @Test
  void theRejectionEncodesTheNaturalLikeEncodeInteger() {
    for (BigInteger minor : MINORS) {
      ConwayApplyTxErr.ProposalCantFollow pcf =
          new ConwayApplyTxErr.ProposalCantFollow(null, 12, minor, 12, BigInteger.ONE);
      byte[] wire = HardForkApplyTxErrCodec.encode(pcf);
      byte[] expected = new CborWriter().writeArrayHeader(2).writeUInt(12).writeInteger(minor).toByteArray();
      assertTrue(contains(wire, expected), "wire carries [12, " + minor + "] byte-identically");
      if (minor.bitLength() > 64) {
        // bignum: tag 2 over the minimal big-endian magnitude
        assertTrue(contains(wire, new byte[] {(byte) 0xc2, (byte) (0x40 + minor.toByteArray().length - (minor.toByteArray()[0] == 0 ? 1 : 0))}));
      }
      Optional<ConwayApplyTxErr> back = HardForkApplyTxErrCodec.decodeFirst(wire);
      assertTrue(back.isPresent(), "round trip decodes for " + minor);
      ConwayApplyTxErr.ProposalCantFollow got = (ConwayApplyTxErr.ProposalCantFollow) back.get();
      assertEquals(minor, got.proposedMinor());
      assertEquals(BigInteger.ONE, got.currentMinor());
    }
  }

  @Test
  void pvCanFollowComparesTheMinorExactly() throws Exception {
    Method m =
        LedgerValidator.class.getDeclaredMethod(
            "pvCanFollow", Governance.ProtocolVersion.class, Governance.ProtocolVersion.class);
    m.setAccessible(true);
    BigInteger b = TWO.pow(64);
    assertTrue(can(m, 12, b.subtract(BigInteger.ONE), 12, b), "2^64-1 -> 2^64");
    assertTrue(can(m, 12, b, 12, b.add(BigInteger.ONE)), "2^64 -> 2^64+1");
    assertFalse(can(m, 12, b, 12, b), "same version");
    assertFalse(can(m, 12, b, 12, TWO.pow(72)), "2^64 -> 2^72 skips");
    assertFalse(can(m, 12, b, 12, b.subtract(BigInteger.ONE)), "backwards");
    assertTrue(can(m, 12, b, 13, BigInteger.ZERO), "next major at minor 0");
    assertFalse(can(m, 12, b, 13, BigInteger.ONE), "next major needs minor 0");
    assertTrue(can(m, 12, BigInteger.valueOf(0xFFFF_FFFFL), 12, BigInteger.ZERO), "Word32 wrap");
  }

  private static boolean can(Method m, long maj1, BigInteger min1, long maj2, BigInteger min2)
      throws Exception {
    return (boolean)
        m.invoke(null, new Governance.ProtocolVersion(maj1, min1), new Governance.ProtocolVersion(maj2, min2));
  }

  private static boolean contains(byte[] hay, byte[] needle) {
    outer:
    for (int s = 0; s + needle.length <= hay.length; s++) {
      for (int k = 0; k < needle.length; k++) {
        if (hay[s + k] != needle[k]) continue outer;
      }
      return true;
    }
    return false;
  }
}
