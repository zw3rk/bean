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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferDiscipline;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Unauthenticated announcements cannot establish issuer equivocation evidence. */
final class LeiosEquivocationGuardIssuerScopeTest {
  private static DemoLeiosNotify.BlockAnnouncement fixture() throws Exception {
    try (var in = LeiosEquivocationGuardIssuerScopeTest.class.getResourceAsStream(
        "/leios/notify-w32-announcement-rb51942.cbor")) {
      assertNotNull(in);
      return (DemoLeiosNotify.BlockAnnouncement) DemoLeiosNotify.decode(in.readAllBytes());
    }
  }

  private static DemoLeiosNotify.BlockAnnouncement conflicting(
      DemoLeiosNotify.BlockAnnouncement original, int seed) {
    byte[] hash = new byte[32];
    hash[0] = (byte) seed;
    return new DemoLeiosNotify.BlockAnnouncement(
        new DemoLeiosNotify.Announcement(hash, 123), original.rbHeader());
  }

  @Test
  void unauthenticatedAnnouncementsCannotPoisonLaterBody() throws Exception {
    var original = fixture();
    long slot = LeiosOfferDiscipline.announcedPoint(original).orElseThrow().slot();
    var store = new LeiosRelayStore();
    var first = conflicting(original, 1);
    assertTrue(store.putAnnouncement(first));
    assertFalse(store.putAnnouncement(first), "point deduplication remains intact");
    assertTrue(store.putAnnouncement(conflicting(original, 2)));
    var body = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 5)));
    var point = new DemoPoint(slot, body.computeEbHash());
    store.putEb(point, body);
    assertTrue(store.block(point).isPresent(), "unvalidated hints cannot blacklist the slot");
    assertEquals(0, store.equivocationRefusals());
  }

  @Test
  void unauthenticatedAnnouncementCannotPoisonAlreadyHeldBody() throws Exception {
    var original = fixture();
    long slot = LeiosOfferDiscipline.announcedPoint(original).orElseThrow().slot();
    var store = new LeiosRelayStore();
    var body = new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 5)));
    var point = new DemoPoint(slot, body.computeEbHash());
    store.putEb(point, body);
    assertTrue(store.putAnnouncement(conflicting(original, 1)));
    store.putEb(point, body);
    assertTrue(store.block(point).isPresent());
    assertEquals(0, store.equivocationRefusals(), "repeat body admission stays idempotent");
  }
}
