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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * ZD141, ZD142 and ZD143: the governance checkpoint decoder is fail-loud ("never returns a
 * partially-restored state"), so it must not pre-size tables from the unvalidated wire count
 * (ZD141), must not collapse a duplicated map key into the last value (ZD142), and must not accept
 * a negative long, which is how a uint64 at or above 2^63 reads (ZD143).
 */
final class Regression_zd141_143_gov_checkpoint_decode {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] rewardAccount() {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0;
    return acct;
  }

  private static GovActionId id(int b) {
    return new GovActionId(filled(32, b), 0);
  }

  private static GovState gov(long deposit, int... ids) {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    for (int b : ids) {
      tabled.put(
          id(b), new ProposalProcedure(deposit, rewardAccount(), new GovAction.InfoAction()));
    }
    return GovState.restore(tabled, Map.of(), Map.of());
  }

  private static byte[] encode(GovState gov, OptionalLong snapshotEpoch) {
    return GovStateCheckpointCodec.encode(gov, VoteDelegationState.EMPTY, snapshotEpoch, Map.of());
  }

  // ---- ZD143 ------------------------------------------------------------------------------

  @Test
  void aNegativeProposalDepositIsRefused() {
    byte[] bytes = encode(gov(-1L, 0x01), OptionalLong.empty());
    IllegalStateException refusal =
        assertThrows(IllegalStateException.class, () -> GovStateCheckpointCodec.decode(bytes));
    assertTrue(refusal.getMessage().contains("proposal deposit"), refusal.getMessage());
  }

  @Test
  void aNegativeSnapshotEpochIsRefused() {
    byte[] bytes = encode(gov(1_000_000L, 0x01), OptionalLong.of(-1L));
    IllegalStateException refusal =
        assertThrows(IllegalStateException.class, () -> GovStateCheckpointCodec.decode(bytes));
    assertTrue(refusal.getMessage().contains("snapshot epoch"), refusal.getMessage());
  }

  @Test
  void ordinaryValuesStillRoundTrip() {
    byte[] bytes = encode(gov(1_000_000L, 0x01, 0x02), OptionalLong.of(7L));
    GovStateCheckpointCodec.GovStateCheckpoint decoded =
        GovStateCheckpointCodec.decode(bytes);
    assertEquals(2, decoded.gov().tabledProposals().size());
    assertEquals(1_000_000L, decoded.gov().tabledProposals().get(id(0x01)).deposit());
    assertEquals(OptionalLong.of(7L), decoded.snapshotEpoch());
  }

  // ---- ZD142 ------------------------------------------------------------------------------

  @Test
  void aDuplicatedTabledKeyIsRefusedNotCollapsed() {
    byte[] bytes = encode(gov(1_000_000L, 0x01, 0x02), OptionalLong.empty());
    // Rewrite the second proposal id (32 x 0x02) into a copy of the first (32 x 0x01).
    byte[] needle = filled(32, 0x02);
    byte[] forged = bytes.clone();
    int at = indexOf(forged, needle);
    assertTrue(at >= 0, "fixture: the second id is present once");
    System.arraycopy(filled(32, 0x01), 0, forged, at, 32);
    IllegalStateException refusal =
        assertThrows(IllegalStateException.class, () -> GovStateCheckpointCodec.decode(forged));
    assertTrue(refusal.getMessage().contains("duplicate"), refusal.getMessage());
  }

  // ---- ZD141 ------------------------------------------------------------------------------

  @Test
  void aHugeDeclaredCountDoesNotSizeTheTable() {
    // The tabled map declares 10^9 entries but holds one: only the table sizing is measured.
    byte[] one = encode(gov(1_000_000L, 0x01), OptionalLong.empty());
    // top array(N) text(magic) uint(version) map(1) ... : swap the map(1) header (0xa1) for
    // map(10^9) (0xba + 4 bytes), which is 4 bytes longer.
    int mapHeader = indexOfMapHeader(one);
    byte[] forged = new byte[one.length + 4];
    System.arraycopy(one, 0, forged, 0, mapHeader);
    byte[] header = new CborWriter().writeMapHeader(1_000_000_000L).toByteArray();
    assertEquals(5, header.length);
    System.arraycopy(header, 0, forged, mapHeader, 5);
    System.arraycopy(one, mapHeader + 1, forged, mapHeader + 5, one.length - mapHeader - 1);

    ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    long before = mx.getThreadAllocatedBytes(Thread.currentThread().threadId());
    assertThrows(RuntimeException.class, () -> GovStateCheckpointCodec.decode(forged));
    long allocated = mx.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before;
    assertTrue(allocated < (64L << 20), "a 10^9 count must not size a table: " + allocated);
  }

  private static int indexOfMapHeader(byte[] bytes) {
    // The first map in the document is the tabled-proposals map (0xa1 = map(1)); the array header,
    // the magic text and the version uint precede it and none of them is 0xa1.
    for (int i = 0; i < bytes.length; i++) {
      if ((bytes[i] & 0xFF) == 0xA1) {
        return i;
      }
    }
    throw new AssertionError("no map header");
  }

  private static int indexOf(byte[] hay, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
