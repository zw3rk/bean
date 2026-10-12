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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * FS-W4b finding: the pulser freeze sidecar's bytes differed between two JVM runs over the same
 * chain. A seat of the frozen {@link CommitteeState} holds a hot credential and a flag, not the
 * cold credential it belongs to, and {@code PulserFreezeSidecarCodec} writes the seats in list
 * order. {@link GovernanceBoot#committeeStateFrom} built that list by walking {@link
 * CommitteeMembership#members}, which was a {@code Map.copyOf}: the JDK salts that map's iteration
 * order per process. Mainnet's seven members came out in 14 different orders over 200 JVM starts,
 * so the catch-up parity compare failed on the freeze items in about nine pairs of ten.
 *
 * <p>Fix: the membership holds its members in one fixed order ({@link CommitteeMembership#ORDER}),
 * so every walk of it, the seat list included, is the same on every JVM.
 *
 * <p>Twelve members, so that the fixed order is not, by accident, one of the orders a salted map
 * can produce (it has at most two per member).
 */
final class Regression_fsw4b_committee_seats_follow_the_cold_credential_order {

  /** Cold credentials in the expected order: key hashes first, then by hash as unsigned bytes. */
  private static final List<Credential> COLD_IN_ORDER =
      List.of(
          Credential.keyHash(filled(0x02)),
          Credential.keyHash(filled(0x10)),
          Credential.keyHash(filled(0x41)),
          Credential.keyHash(filled(0x7F)),
          Credential.keyHash(filled(0x80)),
          Credential.keyHash(filled(0xB6)),
          Credential.keyHash(filled(0xE3)),
          Credential.keyHash(filled(0xFF)),
          Credential.scriptHash(filled(0x01)),
          Credential.scriptHash(filled(0x41)),
          Credential.scriptHash(filled(0x9C)),
          Credential.scriptHash(filled(0xFE)));

  @Test
  void theMembersAreWalkedInTheFixedOrderWhateverOrderTheyCameIn() {
    for (Map<Credential, Long> source : List.of(reversed(), hashed())) {
      var membership = new CommitteeMembership(source, Ratio.of(2, 3), true);

      assertEquals(COLD_IN_ORDER, new ArrayList<>(membership.members().keySet()));
      assertEquals(reversed(), membership.members(), "the same members with the same terms");
    }
  }

  @Test
  void theSeatsAreInTheOrderOfTheirColdCredentials() {
    // Each member authorised its own hot key, so a seat names the member it belongs to.
    Map<Credential, Optional<Credential>> hotKeys = new HashMap<>();
    List<Credential> hotInColdOrder = new ArrayList<>();
    for (int i = 0; i < COLD_IN_ORDER.size(); i++) {
      Credential hot = Credential.keyHash(filled(0x20 + i));
      hotKeys.put(COLD_IN_ORDER.get(i), Optional.of(hot));
      hotInColdOrder.add(hot);
    }

    for (Map<Credential, Long> source : List.of(reversed(), hashed())) {
      CommitteeState state =
          GovernanceBoot.committeeStateFrom(
              new CommitteeMembership(source, Ratio.of(2, 3), true), hotKeys, 7, 501);

      assertEquals(
          hotInColdOrder,
          state.members().stream().map(CommitteeMember::hotCredential).map(Optional::get).toList());
    }
  }

  /** The members in the reverse of the fixed order; every term is the member's index + 600. */
  private static Map<Credential, Long> reversed() {
    Map<Credential, Long> out = new LinkedHashMap<>();
    for (int i = COLD_IN_ORDER.size() - 1; i >= 0; i--) {
      out.put(COLD_IN_ORDER.get(i), 600L + i);
    }
    return out;
  }

  /** The same members in a hash map's order. */
  private static Map<Credential, Long> hashed() {
    return new HashMap<>(reversed());
  }

  private static byte[] filled(int b) {
    byte[] out = new byte[28];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
