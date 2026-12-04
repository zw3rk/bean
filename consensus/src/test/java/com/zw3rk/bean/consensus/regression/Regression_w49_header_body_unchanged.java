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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * W49 keeps the 12-field Dijkstra header and the cert-carrying block body byte-for-byte: the
 * rc-2026w49 freeze changed neither {@code header_body} (still {@code leios_certified : bool} at
 * index 10 and {@code leios_announcement : [hash32, uint32] / nil} at index 11, dijkstra.cddl
 * {@code :106-118}) nor {@code block_body} ({@code [txs, leios_certificate / nil,
 * peras_certificate / nil]}, dijkstra.cddl {@code :48-53}). The generation gates that select the
 * 12-field rules ({@code atLeast(W42)}) therefore cover W49 unchanged.
 */
final class Regression_w49_header_body_unchanged {

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in = Regression_w49_header_body_unchanged.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + path + " not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void w49ForcesTheTwelveFieldForgeAndRefusesV1() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    for (LeiosHeaderMode mode :
        new LeiosHeaderMode[] {LeiosHeaderMode.AUTO, LeiosHeaderMode.V2}) {
      assertTrue(
          mode.dijkstraForgeIsTwelveFields(LeiosPrototype.W49, () -> false),
          mode + " forges 12 fields under W49");
      mode.requireConsistentWith(LeiosPrototype.W49);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosHeaderMode.V1.requireConsistentWith(LeiosPrototype.W49));
  }

  @Test
  void w49DecodesTheTwelveFieldHeaderGolden() throws IOException {
    LeiosPrototype.arm(LeiosPrototype.W49);
    PraosHeader h12 = PraosHeader.decode(fixture("/leios/header-dijkstra-12field.cbor"));
    assertTrue(h12.leiosCertified(), "golden leios_certified is true");
    assertTrue(h12.leiosAnnouncement().isPresent(), "golden leios_announcement is present");
    BlockHeader bh = BlockHeader.decode(fixture("/leios/header-dijkstra-12field-ns8.cbor"));
    assertTrue(bh.isDijkstra(), "ns8 telescope index 7 ⇒ Dijkstra");
    assertEquals(3, bh.blockNo());
  }
}
