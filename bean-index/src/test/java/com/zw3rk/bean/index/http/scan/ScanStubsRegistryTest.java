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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.index.http.JsonParser;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * The <b>derived-registry drift guard</b> (task&nbsp;#74). The cardanoscan stub registry is no
 * longer a hand-maintained {@code REASONS} map: it is the union of the reshapers' co-located {@link
 * ScanStubs.Resource} tables, and every reshaper's stub site resolves its reason from the same
 * table. This test proves the two halves cannot silently drift by <b>rendering every reshaper
 * against an unwired substrate</b> (so every documented null fires), collecting the dotted keys of
 * the fields that came back null-and-registered, and asserting that union <b>equals</b> {@link
 * ScanStubs#registeredKeys()} — so:
 *
 * <ul>
 *   <li>a <b>stale/orphaned reason</b> (a registry key no reshaper ever emits) makes the union a
 *       strict subset ⇒ the assertion fails;
 *   <li>an <b>undocumented stub</b> ({@link ScanStubs.Resource#stub} for a field absent from its
 *       table) throws at the site the first time that path renders — proven directly below.
 * </ul>
 *
 * <p>Because the reason lives with the null and the global registry derives from the same tables,
 * "never manually keep it in sync" is mechanically enforced rather than hoped for.
 */
final class ScanStubsRegistryTest {

  /**
   * The union of the dotted keys the reshapers actually emit as null on a fully-unwired substrate
   * MUST equal the derived registry — no orphaned reason, and every registered key really
   * reachable.
   */
  @Test
  void derivedRegistryEqualsTheUnionOfUnwiredStubSites() {
    TreeSet<String> emitted = new TreeSet<>();

    // Each reshaper rendered with no accounting / genesis-clock / trackers wired, so every
    // documented null fires. The block/tx/network/epoch reshapers render directly; pool / account /
    // asset / drep go through ScanGoldenScenario (shared unwired construction).
    collect(emitted, ScanStubs.BLOCK, ScanGoldenScenario.render("block", blockIn()));
    collect(emitted, ScanStubs.TRANSACTION, ScanGoldenScenario.render("transaction", txIn()));
    collect(emitted, ScanStubs.ASSET, ScanGoldenScenario.render("asset", assetIn()));
    collect(emitted, ScanStubs.POOL, ScanGoldenScenario.render("pool", poolIn()));
    collect(emitted, ScanStubs.REWARD_ACCOUNT, ScanGoldenScenario.render("account", Map.of()));
    collect(emitted, ScanStubs.NETWORK, ScanGoldenScenario.render("networkState", Map.of()));
    collect(emitted, ScanStubs.PROTOCOL_PARAMS, ScanGoldenScenario.render("networkParams", ppIn()));
    collect(emitted, ScanStubs.EPOCH, ScanGoldenScenario.render("epoch", Map.of()));
    collect(emitted, ScanStubs.GOVERNANCE, ScanGoldenScenario.render("drep", Map.of()));
    collect(emitted, ScanStubs.GOVERNANCE, ScanGoldenScenario.render("govAction", govIn()));
    // The constitutional-committee state (no provider committee query wired ⇒ null-stubbed).
    collect(emitted, ScanStubs.GOVERNANCE, new ScanGovApi(new LedgerProjection()).committeeState());

    assertEquals(
        new TreeSet<>(ScanStubs.registeredKeys()),
        emitted,
        "the derived registry must equal the set of fields the reshapers actually null-stub");
  }

  /**
   * An <b>undocumented stub</b> — a {@link ScanStubs.Resource#stub} call for a field the resource's
   * table does not register — fails loudly at the site (the drift is caught the first time the path
   * renders, not by a divergent /_meta/stubs later).
   */
  @Test
  void anUnregisteredStubSiteThrows() {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> ScanStubs.POOL.stub(Json.obj(), "notARegisteredPoolField"));
    assertTrue(e.getMessage().contains("undocumented cardanoscan stub"), e.getMessage());
    assertTrue(e.getMessage().contains("pool.notARegisteredPoolField"), e.getMessage());
  }

  /** A registered stub site emits {@code "<field>":null} (the documented full-shape contract). */
  @Test
  void aRegisteredStubSiteEmitsNull() {
    assertEquals("{\"liveStake\":null}", ScanStubs.POOL.stub(Json.obj(), "liveStake").build());
  }

  // ---- walk a rendered object for its null, registered leaves ----------------------------------

  private static void collect(TreeSet<String> into, ScanStubs.Resource resource, String body) {
    Object parsed = JsonParser.parse(body);
    assertTrue(parsed instanceof Map<?, ?>, "expected an object body: " + body);
    ((Map<?, ?>) parsed)
        .forEach(
            (field, value) -> {
              if (value == null && resource.isStub((String) field)) {
                into.add(resource.keyOf((String) field));
              }
            });
  }

  // ---- minimal unwired inputs for ScanGoldenScenario -------------------------------------------

  private static Map<String, Object> blockIn() {
    Map<String, Object> in = new LinkedHashMap<>();
    in.put("blockHash", bd(0xAA));
    in.put("header", Map.of("issuer", bd(0x0b)));
    return in; // no slotTime wired ⇒ timestamp null-stubbed
  }

  private static Map<String, Object> txIn() {
    Map<String, Object> in = new LinkedHashMap<>();
    in.put("tx", Map.of("txId", bd(0x11)));
    in.put("block", Map.of("hash", bd(0x22)));
    return in; // no slotTime + no metadata ⇒ timestamp + metadata null-stubbed
  }

  private static Map<String, Object> assetIn() {
    return Map.of("assetName", ""); // minted, no on-chain metadata ⇒ metadata null-stubbed
  }

  private static Map<String, Object> poolIn() {
    return Map.of("margin", new BigDecimal("0")); // no accounting ⇒ stake/pledge/saturation stubbed
  }

  private static Map<String, Object> ppIn() {
    // A partial (Shelley-only) genesis seed: the later-era fields are the documented null stubs.
    return Map.of("complete", Boolean.FALSE, "params", Map.of());
  }

  private static Map<String, Object> govIn() {
    return Map.of("drepVote", "YES", "poolVote", "YES"); // no accounting ⇒ votingPower null-stubbed
  }

  private static BigDecimal bd(int v) {
    return new BigDecimal(v);
  }
}
