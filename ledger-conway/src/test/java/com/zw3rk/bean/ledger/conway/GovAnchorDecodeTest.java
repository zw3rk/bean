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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The governance anchors bean used to drop are now captured for the metadata archive (Workstream
 * E): a proposal's rationale anchor, a {@code new_constitution} action's document anchor, and each
 * vote's rationale anchor — none of which are script-visible (golden-safe, see
 * TranslationGoldenTest).
 */
final class GovAnchorDecodeTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void capturesProposalRationaleAnchor() {
    byte[] hash = filled(32, 0x11);
    byte[] body =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20) // proposal_procedures
            .writeArrayHeader(1)
            .writeArrayHeader(4) // [deposit, reward_account, gov_action, anchor]
            .writeUInt(1_000_000L)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6) // gov_action = info_action [6]
            .writeArrayHeader(2)
            .writeText("https://prop.example/rationale")
            .writeBytes(hash) // anchor = [url, data_hash]
            .toByteArray();

    Governance.ProposalProcedure p = Governance.fromTxBody(body).proposals().get(0);
    assertEquals("https://prop.example/rationale", p.anchor().orElseThrow().url());
    assertArrayEquals(hash, p.anchor().orElseThrow().hash());
  }

  @Test
  void capturesConstitutionDocumentAnchor() {
    byte[] hash = filled(32, 0x22);
    byte[] body =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(20)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(2_000_000L)
            .writeBytes(filled(29, 0xE1))
            .writeArrayHeader(3) // gov_action = [5, prev/nil, constitution]
            .writeUInt(5)
            .writeNull() // prev gov_action_id / nil
            .writeArrayHeader(2) // constitution = [anchor, scripthash/nil]
            .writeArrayHeader(2)
            .writeText("https://const.example/doc")
            .writeBytes(hash)
            .writeNull() // scripthash / nil
            .writeNull() // the proposal's own (rationale) anchor — nil here
            .toByteArray();

    var nc =
        (Governance.GovAction.NewConstitution)
            Governance.fromTxBody(body).proposals().get(0).action();
    assertEquals("https://const.example/doc", nc.anchor().orElseThrow().url());
    assertArrayEquals(hash, nc.anchor().orElseThrow().hash());
  }

  @Test
  void capturesVoteRationaleAnchor() {
    byte[] hash = filled(32, 0x33);
    byte[] body =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(19) // voting_procedures
            .writeMapHeader(1) // { voter => { gov_action_id => voting_procedure } }
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0x44)) // voter = [role, hash]
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x55))
            .writeUInt(0) // gov_action_id = [txid, index]
            .writeArrayHeader(2)
            .writeUInt(1) // voting_procedure = [vote, anchor/nil]
            .writeArrayHeader(2)
            .writeText("https://vote.example/why")
            .writeBytes(hash)
            .toByteArray();

    Map<Governance.GovActionId, Cert.Anchor> byAction =
        Governance.fromTxBody(body).voteAnchors().values().iterator().next();
    Cert.Anchor anchor = byAction.values().iterator().next();
    assertEquals("https://vote.example/why", anchor.url());
    assertArrayEquals(hash, anchor.hash());
  }
}
