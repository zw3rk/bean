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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * PARAM-RESTORE (phase 2): {@link SnapshotLoader#leiosParamsOf} reads the Leios keys 40-48 from
 * indices 37-45 of a served {@code PParams} array (an update key {@code k >= 16} is at index
 * {@code k - 3}, {@code Enact.arrayIndexForUpdateKey}). A Conway-length array has none.
 */
final class SnapshotLoaderLeiosParamsTest {

  /** An array of {@code length} entries; Leios slots 37-45 hold the magic-164 epoch-24 set. */
  private static byte[] array(int length, boolean badQuorum) {
    CborWriter w = new CborWriter().writeArrayHeader(length);
    for (int i = 0; i < length; i++) {
      switch (i) {
        case 37 -> w.writeUInt(1_000); // key 40 leiosAnnouncementPeriod
        case 38 -> w.writeUInt(4_000); // key 41 leiosVotePeriod
        case 39 -> w.writeUInt(40_000); // key 42 leiosDiffusionPeriod
        case 40 -> w.writeUInt(900); // key 43 leiosCommitteeSize
        case 41 -> { // key 44 leiosQuorumStakeThreshold
          if (badQuorum) {
            w.writeUInt(3);
          } else {
            w.writeTag(30).writeArrayHeader(2).writeUInt(3).writeUInt(4);
          }
        }
        case 42 -> w.writeUInt(308_000); // key 45 maxEndorserBlockReferencesSize
        case 43 -> w.writeUInt(2_000_000); // key 46 maxEndorserBlockTxsSize
        case 44 -> w.writeArrayHeader(2).writeUInt(11).writeUInt(22); // key 47 ExUnits
        case 45 -> w.writeUInt(4_000_000); // key 48 maxRefScriptSizePerEndorserBlock
        default -> w.writeUInt(i); // every other entry is skipped
      }
    }
    return w.toByteArray();
  }

  @Test
  void aW36LengthArrayYieldsTheNineKeysFromIndices37To45() {
    SnapshotLoader.LeiosArrayParams p =
        SnapshotLoader.leiosParamsOf(array(46, false)).orElseThrow();
    assertEquals(1_000, p.announcementPeriodMs());
    assertEquals(4_000, p.votePeriodMs());
    assertEquals(40_000, p.diffusionPeriodMs());
    assertEquals(900, p.committeeSize());
    assertEquals(new Ratio(BigInteger.valueOf(3), BigInteger.valueOf(4)), p.quorumThreshold());
    assertEquals(308_000, p.maxEndorserBlockReferencesSize());
    assertEquals(2_000_000, p.maxEndorserBlockTxsSize());
    assertEquals(11, p.maxEndorserBlockExecutionUnitsMemory());
    assertEquals(22, p.maxEndorserBlockExecutionUnitsSteps());
    assertEquals(4_000_000, p.maxRefScriptSizePerEndorserBlock());
  }

  @Test
  void aW42LengthArrayYieldsTheSameValues() {
    assertEquals(
        SnapshotLoader.leiosParamsOf(array(46, false)),
        SnapshotLoader.leiosParamsOf(array(54, false)));
  }

  @Test
  void aConwayLengthOrTruncatedArrayHasNoLeiosKeys() {
    assertTrue(SnapshotLoader.leiosParamsOf(array(31, false)).isEmpty());
    assertTrue(SnapshotLoader.leiosParamsOf(array(45, false)).isEmpty(), "key 48 is index 45");
    assertEquals(Optional.empty(), SnapshotLoader.leiosParamsOf(array(0, false)));
  }

  /** C5: an indefinite-length pparams array (0x9f ... 0xff) reads the same Leios keys. */
  @Test
  void anIndefiniteLengthArrayYieldsTheSameValues() {
    byte[] definite = array(46, false);
    // the definite header of 46 entries is 0x98 0x2e; swap it for the indefinite one + a break
    assertEquals(0x98, definite[0] & 0xff);
    byte[] indefinite = new byte[definite.length - 2 + 1 + 1];
    indefinite[0] = (byte) 0x9f;
    System.arraycopy(definite, 2, indefinite, 1, definite.length - 2);
    indefinite[indefinite.length - 1] = (byte) 0xff;
    assertEquals(
        SnapshotLoader.leiosParamsOf(definite), SnapshotLoader.leiosParamsOf(indefinite));
  }

  /** C5: -1 in the reference-script cap slots (indices 31, 32) does not disturb the Leios keys. */
  @Test
  void anArrayWithMinusOneCapsStillYieldsTheLeiosKeys() {
    CborWriter w = new CborWriter().writeArrayHeader(46);
    for (int i = 0; i < 46; i++) {
      switch (i) {
        case 31, 32 -> w.writeInt(-1); // maxRefScriptSizePerBlock / PerTx unset
        case 37 -> w.writeUInt(1_000);
        case 38 -> w.writeUInt(4_000);
        case 39 -> w.writeUInt(40_000);
        case 40 -> w.writeUInt(900);
        case 41 -> w.writeTag(30).writeArrayHeader(2).writeUInt(3).writeUInt(4);
        case 42 -> w.writeUInt(308_000);
        case 43 -> w.writeUInt(2_000_000);
        case 44 -> w.writeArrayHeader(2).writeUInt(11).writeUInt(22);
        case 45 -> w.writeUInt(4_000_000);
        default -> w.writeUInt(i);
      }
    }
    assertEquals(
        SnapshotLoader.leiosParamsOf(array(46, false)),
        SnapshotLoader.leiosParamsOf(w.toByteArray()));
  }

  /** The state nesting {@code SnapshotLoader} walks, around cur (field 3) and optional prev. */
  private static byte[] state(byte[] cur, byte[] prev, boolean prevNull, boolean noField4) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(noField4 ? 4 : 5)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeEncoded(cur);
    if (!noField4) {
      if (prevNull) {
        w.writeNull();
      } else {
        w.writeEncoded(prev);
      }
    }
    return w.toByteArray();
  }

  @Test
  void thePreviousArrayIsReadFromGovStateFieldFourWhenThereIsOne() {
    byte[] cur = array(46, false);
    byte[] prev = array(54, false);
    assertEquals(
        java.util.Arrays.toString(prev),
        java.util.Arrays.toString(
            SnapshotLoader.rawPreviousProtocolParams(state(cur, prev, false, false))
                .orElseThrow()));
    assertEquals(
        Optional.empty(), SnapshotLoader.rawPreviousProtocolParams(state(cur, null, true, false)));
    assertEquals(
        Optional.empty(), SnapshotLoader.rawPreviousProtocolParams(state(cur, null, false, true)));
    byte[] rawCur = SnapshotLoader.rawProtocolParams(state(cur, prev, false, false));
    assertTrue(SnapshotLoader.leiosParamsOf(rawCur).isPresent());
  }

  @Test
  void aLongEnoughArrayWithAWronglyTypedEntryIsRefusedNotIgnored() {
    assertThrows(RuntimeException.class, () -> SnapshotLoader.leiosParamsOf(array(46, true)));
  }
}
