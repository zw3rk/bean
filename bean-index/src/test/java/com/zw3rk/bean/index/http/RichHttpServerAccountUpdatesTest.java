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

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.OffHeapIndex;
import com.zw3rk.bean.kalxas.model.Credential;
import com.zw3rk.bean.ledger.conway.Cert;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Koios-parity account-update route ({@code /account/{stake}/updates} = account_updates /
 * account_update_history) — increment C. Seeds a registration → delegation → deregistration across
 * slots from the tx certificates, then asserts the ordered events + the delegation pool id; a
 * rollback drops the events it undid (regression); InMemory ≡ OffHeap.
 */
final class RichHttpServerAccountUpdatesTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] STAKE = Fixtures.hash28(0x44);
  private static final byte[] POOL = Fixtures.hash28(0x0B);
  private final Credential stake = Credential.keyHash(STAKE);
  private final String rewardHex = rewardAddrHex(STAKE);

  private InMemoryIndex index;
  private RichHttpServer server;
  private String base;
  private HttpClient client;

  private static String rewardAddrHex(byte[] hash) {
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE0; // stake-key reward address (testnet)
    System.arraycopy(hash, 0, reward, 1, 28);
    return HexFormat.of().formatHex(reward);
  }

  private static void seed(Consumer<IngestBlock> apply) {
    apply.accept(
        certBlock(
            100,
            0xA1,
            0x10,
            new Cert.RegStaking(
                com.zw3rk.bean.ledger.conway.Credential.keyHash(STAKE),
                OptionalLong.empty())));
    apply.accept(
        certBlock(
            200,
            0xB2,
            0x20,
            new Cert.DelegStaking(
                com.zw3rk.bean.ledger.conway.Credential.keyHash(STAKE),
                new Cert.Delegatee.Stake(POOL))));
    apply.accept(
        certBlock(
            300,
            0xC3,
            0x30,
            new Cert.UnRegStaking(
                com.zw3rk.bean.ledger.conway.Credential.keyHash(STAKE),
                OptionalLong.empty())));
  }

  private static IngestBlock certBlock(long slot, int hashFill, int txFill, Cert cert) {
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        slot,
        List.of(Fixtures.btx(Fixtures.txCerts(txFill, List.of(cert)))));
  }

  @BeforeEach
  void setUp() throws Exception {
    index = new InMemoryIndex();
    seed(index::apply);
    server = new RichHttpServer(index);
    base = "http://127.0.0.1:" + server.start(0);
    client = HttpClient.newHttpClient();
  }

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.close();
    }
  }

  private HttpResponse<String> get(String path) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void accountUpdatesAreOrderedWithDelegationTarget() throws Exception {
    HttpResponse<String> r = get("/account/" + rewardHex + "/updates");
    assertEquals(200, r.statusCode());
    String b = r.body();
    assertTrue(b.contains("\"action\":\"registration\""), b);
    assertTrue(b.contains("\"action\":\"delegation\""), b);
    assertTrue(b.contains("\"action\":\"deregistration\""), b);
    assertTrue(b.contains("\"pool_id\":\"" + HEX.formatHex(POOL) + "\""), b);
    // Oldest first: registration (slot 100) precedes deregistration (slot 300).
    assertTrue(b.indexOf("\"slot\":100") < b.indexOf("\"slot\":300"), b);
  }

  @Test
  void unknownAccountIsEmpty() throws Exception {
    String other = rewardAddrHex(Fixtures.hash28(0xEE));
    assertEquals("[]", get("/account/" + other + "/updates").body());
  }

  @Test
  void rollbackUndoesTheEventsItRolledBack() throws Exception {
    index.rollbackTo(Fixtures.point(200, 0xB2)); // drop the deregistration (slot 300)
    String b = get("/account/" + rewardHex + "/updates").body();
    assertTrue(b.contains("\"action\":\"registration\""), b);
    assertTrue(b.contains("\"action\":\"delegation\""), b);
    assertFalse(b.contains("\"action\":\"deregistration\""), b);
  }

  @Test
  void inMemoryAndOffHeapMatch(@TempDir Path dir) throws Exception {
    try (OffHeapIndex off = new OffHeapIndex(dir, 4096)) {
      seed(off::apply);
      List<com.zw3rk.bean.index.QueryIndex.AccountUpdate> mem = index.accountUpdates(stake);
      List<com.zw3rk.bean.index.QueryIndex.AccountUpdate> offUpdates =
          off.accountUpdates(stake);
      assertEquals(3, mem.size());
      assertEquals(mem.size(), offUpdates.size(), "same update count");
      for (int i = 0; i < mem.size(); i++) {
        assertEquals(mem.get(i).type(), offUpdates.get(i).type(), "event " + i + " type");
        assertEquals(mem.get(i).slot(), offUpdates.get(i).slot(), "event " + i + " slot");
      }
    }
  }
}
