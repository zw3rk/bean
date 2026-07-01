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
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.leios.InMemoryLeiosIndex;
import com.zw3rk.bean.index.leios.LeiosDecodeRate;
import com.zw3rk.bean.index.leios.LeiosEb;
import com.zw3rk.bean.index.leios.LeiosEbTxRefs;
import com.zw3rk.bean.index.leios.LeiosFollowerStatus;
import com.zw3rk.bean.index.leios.LeiosIndex;
import com.zw3rk.bean.index.leios.LeiosRbCert;
import com.zw3rk.bean.index.leios.LeiosVote;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class OgmiosLeiosRpcTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void leiosDisabledReturnsMethodNotFound() {
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, null);

    String r = rpc.handleRequest(request("queryLeios/status", "{}"));

    assertTrue(r.contains("\"code\":-32601"), r);
    assertTrue(r.contains("method not found: queryLeios/status"), r);
  }

  @Test
  void leiosMethodsExposeJsonShapes() {
    byte[] eb = filled(32, 0x11);
    byte[] voter = new byte[] {0x01};
    byte[] tx = filled(32, 0x22);
    byte[] block = filled(32, 0x33);
    LeiosIndex leios = sampleLeios(eb, voter, tx, block);
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, null, leios);

    assertTrue(
        rpc.handleRequest(request("queryLeios/endorserBlocks", "{\"slot\":10}"))
            .contains("\"hash\":\"" + HEX.formatHex(eb) + "\""));
    assertTrue(
        rpc.handleRequest(
                request("queryLeios/endorserBlock", "{\"hash\":\"" + HEX.formatHex(eb) + "\"}"))
            .contains("\"decodeRate\":{\"decodedTxs\":1,\"totalTxs\":1}"));
    assertTrue(
        rpc.handleRequest(request("queryLeios/votes", "{\"ebHash\":\"" + HEX.formatHex(eb) + "\"}"))
            .contains("\"voter\":\"" + HEX.formatHex(voter) + "\""));
    assertTrue(
        rpc.handleRequest(
                request("queryLeios/ebTxRefs", "{\"hash\":\"" + HEX.formatHex(eb) + "\"}"))
            .contains("\"txHashes\":[\"" + HEX.formatHex(tx) + "\"]"));
    assertTrue(
        rpc.handleRequest(request("queryLeios/voterParticipation", "{\"from\":0,\"to\":10}"))
            .contains("\"votes\":1"));
    assertTrue(
        rpc.handleRequest(request("queryLeios/onchainCerts", "{\"from\":0,\"to\":20}"))
            .contains("\"blockHash\":\"" + HEX.formatHex(block) + "\""));
    assertTrue(
        rpc.handleRequest(request("queryLeios/status", "{}")).contains("\"state\":\"connected\""));
  }

  @Test
  void leiosVoterParticipationUsesVoteSlots() {
    byte[] ebOutsideRange = filled(32, 0x44);
    byte[] ebMissing = filled(32, 0x45);
    byte[] ebInsideRange = filled(32, 0x46);
    byte[] voter1 = new byte[] {0x01};
    byte[] voter2 = new byte[] {0x02};
    byte[] voter3 = new byte[] {0x03};
    InMemoryLeiosIndex leios = new InMemoryLeiosIndex();
    leios.putEb(new LeiosEb(ebOutsideRange, 5, 5, 0, 0, new byte[0]));
    leios.putEb(new LeiosEb(ebInsideRange, 55, 55, 0, 0, new byte[0]));
    leios.putVotes(
        List.of(
            new LeiosVote(ebOutsideRange, voter1, 50, new byte[0], new byte[0]),
            new LeiosVote(ebMissing, voter2, 60, new byte[0], new byte[0]),
            new LeiosVote(ebInsideRange, voter3, 70, new byte[0], new byte[0])));
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, null, leios);

    String r =
        rpc.handleRequest(request("queryLeios/voterParticipation", "{\"from\":50,\"to\":60}"));

    assertTrue(r.contains("\"voter\":\"" + HEX.formatHex(voter1) + "\""), r);
    assertTrue(r.contains("\"voter\":\"" + HEX.formatHex(voter2) + "\""), r);
    assertFalse(r.contains("\"voter\":\"" + HEX.formatHex(voter3) + "\""), r);
  }

  @Test
  void leiosInvalidParamsReturnInvalidParams() {
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, null, new InMemoryLeiosIndex());

    String r = rpc.handleRequest(request("queryLeios/endorserBlock", "{\"hash\":\"00\"}"));

    assertTrue(r.contains("\"code\":-32602"), r);
    assertTrue(r.contains("invalid params.hash"), r);

    String negative =
        rpc.handleRequest(request("queryLeios/endorserBlocks", "{\"slot\":-1}"));
    assertTrue(negative.contains("\"code\":-32602"), negative);
    assertTrue(negative.contains("params.slot must be non-negative"), negative);

    String reversed =
        rpc.handleRequest(request("queryLeios/voterParticipation", "{\"from\":10,\"to\":1}"));
    assertTrue(reversed.contains("\"code\":-32602"), reversed);
    assertTrue(reversed.contains("params.from must be <= params.to"), reversed);

    String badCertHash =
        rpc.handleRequest(request("queryLeios/onchainCerts", "{\"blockHash\":\"00\"}"));
    assertTrue(badCertHash.contains("\"code\":-32602"), badCertHash);
    assertTrue(badCertHash.contains("invalid params.blockHash"), badCertHash);
  }

  private static LeiosIndex sampleLeios(byte[] eb, byte[] voter, byte[] tx, byte[] block) {
    InMemoryLeiosIndex leios = new InMemoryLeiosIndex();
    leios.putEb(new LeiosEb(eb, 10, 9, 1, 64, new byte[] {0x01, 0x02}));
    leios.putDecodeRate(new LeiosDecodeRate(eb, 1, 1));
    leios.putVotes(List.of(new LeiosVote(eb, voter, 10, new byte[] {0x03}, new byte[0])));
    leios.putEbTxs(new LeiosEbTxRefs(eb, List.of(tx)));
    leios.putRbCert(
        new LeiosRbCert(
            new IndexPoint(20, block), 7, Optional.of(new byte[] {0x04}), Optional.empty()));
    leios.updateFollowerStatus(
        new LeiosFollowerStatus(true, "connected", 20, 1234, Optional.empty()));
    return leios;
  }

  private static String request(String method, String params) {
    return "{\"jsonrpc\":\"2.0\",\"method\":\"" + method + "\",\"params\":" + params + ",\"id\":1}";
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
