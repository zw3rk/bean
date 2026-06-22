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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.leios.EbRecord;
import com.zw3rk.bean.index.leios.EbTxRefs;
import com.zw3rk.bean.index.leios.LeiosEbIndex;
import com.zw3rk.bean.index.leios.VoteRecord;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The {@code queryLeios/*} JSON-RPC surface (plan §5 B.4): exercise {@link OgmiosRpc#dispatch} via
 * {@code handleRequest} against a populated {@link LeiosEbIndex} and assert the JSON shape of each
 * method — {@code endorserBlocks}, {@code votes}, {@code voterParticipation}, {@code ebTxRefs} —
 * plus the disabled-index error path (no NPE when {@code --leios} is off) (rules 4/8).
 */
final class OgmiosLeiosQueryTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  private final byte[] ebA = filled(32, 0x11); // slot 100, 2 refs
  private final byte[] ebB = filled(32, 0x12); // slot 150
  private final byte[] txa1 = filled(32, 0xA1);
  private final byte[] txa2 = filled(32, 0xA2);

  /** A populated index + an {@link OgmiosRpc} wired to it. */
  private OgmiosRpc rpcWithLeios() {
    LeiosEbIndex leios = new LeiosEbIndex(LeiosEbIndex.UNBOUNDED);
    leios.onEb(new EbRecord(ebA, 100, 2, 300, 100), new EbTxRefs(ebA, List.of(txa1, txa2)));
    leios.onEb(new EbRecord(ebB, 150, 0, 0, 150), new EbTxRefs(ebB, List.of()));
    leios.onVotes(
        List.of(
            new VoteRecord(ebA, 1, 100, filled(48, 0x01), true),
            new VoteRecord(ebA, 2, 100, filled(48, 0x02), true),
            new VoteRecord(ebB, 1, 150, filled(48, 0x03), true)));
    leios.onEbTxs(ebA, List.of(filled(20, 0xDE), filled(8, 0xAD))); // synthetic → 0/2
    return new OgmiosRpc(new InMemoryIndex(), null, null, leios);
  }

  private static String req(String method, String params) {
    String p = params == null ? "" : ",\"params\":" + params;
    return "{\"jsonrpc\":\"2.0\",\"method\":\"" + method + "\"" + p + ",\"id\":1}";
  }

  @Test
  void endorserBlocksAtSlotRendersEbFields() {
    String r = rpcWithLeios().handleRequest(req("queryLeios/endorserBlocks", "{\"slot\":100}"));
    assertTrue(r.contains("\"ebHash\":\"" + hex(ebA) + "\""), r);
    assertTrue(r.contains("\"refCount\":2"), r);
    assertTrue(r.contains("\"totalTxBytes\":300"), r);
    assertTrue(r.contains("\"votes\":2"), "EB A has two votes");
    assertTrue(r.contains("\"decodedTxs\":0") && r.contains("\"totalTxs\":2"), "0/2 synthetic");
  }

  @Test
  void endorserBlocksAtUnseenSlotIsEmptyArray() {
    String r = rpcWithLeios().handleRequest(req("queryLeios/endorserBlocks", "{\"slot\":999}"));
    assertTrue(r.contains("\"result\":[]"), r);
  }

  @Test
  void votesForEbRendersVoterFields() {
    String r =
        rpcWithLeios().handleRequest(req("queryLeios/votes", "{\"ebHash\":\"" + hex(ebA) + "\"}"));
    assertTrue(r.contains("\"voterId\":1"), r);
    assertTrue(r.contains("\"voterId\":2"), r);
    assertTrue(r.contains("\"sigValidShape\":true"), r);
    assertFalse(r.contains("\"voterId\":3"), "voter 3 voted only for EB B");
  }

  @Test
  void voterParticipationHistogramOverRange() {
    String r =
        rpcWithLeios()
            .handleRequest(req("queryLeios/voterParticipation", "{\"from\":100,\"to\":200}"));
    // voter 1 voted for A (slot 100) and B (slot 150) → 2; voter 2 voted for A → 1.
    assertTrue(r.contains("\"voterId\":1") && r.contains("\"ebsVoted\":2"), r);
    assertTrue(r.contains("\"voterId\":2") && r.contains("\"ebsVoted\":1"), r);
  }

  @Test
  void ebTxRefsRendersHashes() {
    String r =
        rpcWithLeios()
            .handleRequest(req("queryLeios/ebTxRefs", "{\"ebHash\":\"" + hex(ebA) + "\"}"));
    assertTrue(r.contains("\"ebHash\":\"" + hex(ebA) + "\""), r);
    assertTrue(r.contains(hex(txa1)) && r.contains(hex(txa2)), r);
  }

  @Test
  void ebTxRefsForUnknownEbIsNull() {
    String r =
        rpcWithLeios()
            .handleRequest(
                req("queryLeios/ebTxRefs", "{\"ebHash\":\"" + hex(filled(32, 0x99)) + "\"}"));
    assertTrue(r.contains("\"result\":null"), r);
  }

  @Test
  void disabledIndexReturnsAClearError() {
    OgmiosRpc noLeios = new OgmiosRpc(new InMemoryIndex(), null, null, null);
    String r = noLeios.handleRequest(req("queryLeios/endorserBlocks", "{\"slot\":100}"));
    assertTrue(r.contains("-32601"), r);
    assertTrue(r.contains("leios indexing disabled"), r);
  }

  @Test
  void missingParamYieldsInvalidParamsError() {
    String r = rpcWithLeios().handleRequest(req("queryLeios/votes", "{}"));
    assertTrue(r.contains("-32602"), r);
    assertTrue(r.contains("ebHash"), r);
  }
}
