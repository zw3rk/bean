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
package com.zw3rk.bean.ledger.conway.governance;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * T1 follow-up. A {@code hard_fork_initiation} minor is an exact {@code Natural}: the governance
 * checkpoint and {@link Enact#applyHardFork} write it with {@code writeInteger}, a uint up to
 * {@code 2^64-1} and a tag-2 bignum beyond it. Two properties hold. A bignum minor round-trips
 * through the checkpoint and through the enacted pparams array; {@link Enact#protocolVersionOf}
 * used to read the minor with {@code readUInt}, so one enacted bignum minor broke every later read.
 * A minor that fits {@code Word64} keeps the checkpoint bytes the old {@code writeUInt} encoding
 * produced, so checkpoints written before the change still decode and re-encode identically.
 */
final class Regression_t1_bignum_minor_survives_checkpoint_and_pparams_read {

  private static final BigInteger TWO = BigInteger.TWO;

  /** A one-proposal state: a {@code HardForkInitiation} to {@code 10.minor}. */
  private static GovState hardForkState(ProtocolVersion pv) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0;
    Arrays.fill(acct, 1, 29, (byte) 0x11);
    ProposalProcedure p =
        new ProposalProcedure(
            2_000_000L, acct, new GovAction.HardForkInitiation(Optional.empty(), pv));
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(new GovActionId(new byte[32], 0), p);
    return GovState.restore(tabled, new LinkedHashMap<>(), new LinkedHashMap<>());
  }

  private static byte[] encode(ProtocolVersion pv) {
    return GovStateCheckpointCodec.encode(hardForkState(pv), VoteDelegationState.EMPTY);
  }

  private static ProtocolVersion decodedVersion(byte[] cbor) {
    GovState gov = GovStateCheckpointCodec.decode(cbor).gov();
    ProposalProcedure p = gov.tabledProposals().values().iterator().next();
    return ((GovAction.HardForkInitiation) p.action()).protocolVersion();
  }

  @Test
  void aBignumMinorRoundTripsThroughTheCheckpoint() {
    for (BigInteger minor :
        new BigInteger[] {TWO.pow(64), TWO.pow(72), TWO.pow(64).subtract(BigInteger.ONE)}) {
      ProtocolVersion pv = new ProtocolVersion(10, minor);
      byte[] cbor = encode(pv);
      ProtocolVersion back = decodedVersion(cbor);
      assertEquals(minor, back.exactMinor(), "minor " + minor);
      assertEquals(10, back.major());
      assertArrayEquals(cbor, encode(back), "re-encode is byte-identical for minor " + minor);
    }
  }

  /**
   * The expected bytes were produced by {@code GovStateCheckpointCodec.encode} at {@code
   * 8ff53bf08}, where the minor was written with {@code writeUInt}. Minors 3 and {@code 2^64-1}
   * (the widest uint) bracket the range that must not change.
   */
  @Test
  void aWord64MinorKeepsTheOldUintCheckpointBytes() {
    String prefix =
        "8c736265616e2d676f762d636865636b706f696e7404a1825820"
            + "0000000000000000000000000000000000000000000000000000000000000000"
            + "00841a001e8480581de0"
            + "11111111111111111111111111111111111111111111111111111111"
            + "8301f6820a";
    String suffix = "f6a0a0a08009a0f6a0f6";
    assertEquals(
        prefix + "03" + suffix, HexFormat.of().formatHex(encode(new ProtocolVersion(10, 3))));
    assertEquals(
        prefix + "1bffffffffffffffff" + suffix,
        HexFormat.of().formatHex(encode(new ProtocolVersion(10, -1L))),
        "2^64-1 as the unsigned long view");
  }

  /** A 13-entry pparams array whose idx 12 is {@code [10, 0]}; the other fields are their index. */
  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(13);
    for (int i = 0; i < 12; i++) {
      w.writeUInt(i);
    }
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
    return w.toByteArray();
  }

  @Test
  void anEnactedBignumMinorIsReadBackExactly() {
    for (BigInteger minor : new BigInteger[] {TWO.pow(64), TWO.pow(72)}) {
      byte[] forked = Enact.applyHardFork(pparams(), new ProtocolVersion(11, minor));
      ProtocolVersion read = Enact.protocolVersionOf(forked);
      assertEquals(11, read.major());
      assertEquals(minor, read.exactMinor(), "minor " + minor);
    }
  }

  @Test
  void aWord64EnactedMinorKeepsTheUintBytes() {
    byte[] forked = Enact.applyHardFork(pparams(), new ProtocolVersion(11, 7));
    CborWriter w = new CborWriter().writeArrayHeader(13);
    for (int i = 0; i < 12; i++) {
      w.writeUInt(i);
    }
    w.writeArrayHeader(2).writeUInt(11).writeUInt(7);
    assertArrayEquals(w.toByteArray(), forked);
    assertEquals(new ProtocolVersion(11, 7), Enact.protocolVersionOf(forked));
  }

  @Test
  void aNegativeMinorInThePparamsIsRefused() {
    CborWriter w = new CborWriter().writeArrayHeader(13);
    for (int i = 0; i < 12; i++) {
      w.writeUInt(i);
    }
    w.writeArrayHeader(2).writeUInt(10).writeInt(-1);
    byte[] bad = w.toByteArray();
    assertThrows(IllegalArgumentException.class, () -> Enact.protocolVersionOf(bad));
  }
}
