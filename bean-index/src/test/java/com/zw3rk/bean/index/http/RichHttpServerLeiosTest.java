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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.leios.InMemoryLeiosIndex;
import com.zw3rk.bean.index.leios.LeiosDecodeRate;
import com.zw3rk.bean.index.leios.LeiosEb;
import com.zw3rk.bean.index.leios.LeiosEbTxRefs;
import com.zw3rk.bean.index.leios.LeiosFollowerStatus;
import com.zw3rk.bean.index.leios.LeiosRbCert;
import com.zw3rk.bean.index.leios.LeiosVote;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class RichHttpServerLeiosTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void leiosRoutesReturnJsonWhenEnabled() throws Exception {
    byte[] eb = filled(32, 0x11);
    byte[] voter = new byte[] {0x01};
    byte[] tx = filled(32, 0x22);
    byte[] block = filled(32, 0x33);
    InMemoryLeiosIndex leios = sampleLeios(eb, voter, tx, block);

    try (RichHttpServer server =
        new RichHttpServer(new InMemoryIndex(), null, null, null, 1, null, leios)) {
      String base = "http://127.0.0.1:" + server.start(0);

      assertBodyContains(get(base, "/leios/status"), 200, "\"state\":\"connected\"");
      assertBodyContains(
          get(base, "/leios/ebs?slot=10"), 200, "\"hash\":\"" + HEX.formatHex(eb) + "\"");
      assertBodyContains(
          get(base, "/leios/eb/" + HEX.formatHex(eb)),
          200,
          "\"decodeRate\":{\"decodedTxs\":1,\"totalTxs\":1}");
      assertBodyContains(
          get(base, "/leios/eb/" + HEX.formatHex(eb) + "/votes"),
          200,
          "\"voter\":\"" + HEX.formatHex(voter) + "\"");
      assertBodyContains(
          get(base, "/leios/eb/" + HEX.formatHex(eb) + "/tx-refs"),
          200,
          "\"txHashes\":[\"" + HEX.formatHex(tx) + "\"]");
      assertBodyContains(get(base, "/leios/voters?from=0&to=10"), 200, "\"votes\":1");
      assertBodyContains(
          get(base, "/leios/rb-certs?from=0&to=20"),
          200,
          "\"blockHash\":\"" + HEX.formatHex(block) + "\"");
    }
  }

  @Test
  void leiosDisabledRoutesReturnClear404() throws Exception {
    try (RichHttpServer server = new RichHttpServer(new InMemoryIndex())) {
      String base = "http://127.0.0.1:" + server.start(0);

      HttpResponse<String> r = get(base, "/leios/status");

      assertEquals(404, r.statusCode());
      assertTrue(r.body().contains("leios API is not enabled"), r.body());
    }
  }

  @Test
  void leiosVoterRouteUsesVoteSlots() throws Exception {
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

    try (RichHttpServer server =
        new RichHttpServer(new InMemoryIndex(), null, null, null, 1, null, leios)) {
      String base = "http://127.0.0.1:" + server.start(0);

      HttpResponse<String> r = get(base, "/leios/voters?from=50&to=60");

      assertEquals(200, r.statusCode(), r.body());
      assertTrue(r.body().contains("\"voter\":\"" + HEX.formatHex(voter1) + "\""), r.body());
      assertTrue(r.body().contains("\"voter\":\"" + HEX.formatHex(voter2) + "\""), r.body());
      assertFalse(r.body().contains("\"voter\":\"" + HEX.formatHex(voter3) + "\""), r.body());
    }
  }

  @Test
  void leiosInvalidRestParamsReturnBadRequest() throws Exception {
    try (RichHttpServer server =
        new RichHttpServer(
            new InMemoryIndex(), null, null, null, 1, null, new InMemoryLeiosIndex())) {
      String base = "http://127.0.0.1:" + server.start(0);

      HttpResponse<String> r = get(base, "/leios/eb/0");

      assertBadRequest(r, "error");
      assertBadRequest(get(base, "/leios/eb/0/votes"), "error");
      assertBadRequest(get(base, "/leios/eb/0/tx-refs"), "error");
      assertBadRequest(get(base, "/leios/eb/zz/votes"), "error");
      assertBadRequest(get(base, "/leios/ebs?slot=-1"), "slot must be >= 0");
      assertBadRequest(get(base, "/leios/voters?from=-1&to=10"), "from must be >= 0");
      assertBadRequest(get(base, "/leios/rb-certs?from=10&to=1"), "from must be <= to");
    }
  }

  private static InMemoryLeiosIndex sampleLeios(byte[] eb, byte[] voter, byte[] tx, byte[] block) {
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

  private static HttpResponse<String> get(String base, String path) throws Exception {
    return HttpClient.newHttpClient()
        .send(
            HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
  }

  private static void assertBodyContains(HttpResponse<String> response, int status, String value) {
    assertEquals(status, response.statusCode(), response.body());
    assertTrue(response.body().contains(value), response.body());
  }

  private static void assertBadRequest(HttpResponse<String> response, String value) {
    assertEquals(400, response.statusCode(), response.body());
    assertTrue(response.body().contains(value), response.body());
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
