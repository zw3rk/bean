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
package com.zw3rk.bean.node.pooltool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Request;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Response;
import com.zw3rk.bean.node.forge.ForgeAdoptionOracle.Transport;
import java.io.IOException;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * TDD for {@link PoolToolReporter} — the native replacement for the external
 * cardano-cli+curl "sendmytip" systemd unit. Every case drives {@link PoolToolReporter#report}
 * directly (the same call the {@code TipEvents}-subscriber loop makes on each adopted block); no
 * test touches the real network — a {@link Transport} fake records/controls every exchange.
 */
final class PoolToolReporterTest {

  private static final byte[] HASH =
      HexFormat.of()
          .parseHex("abc0000000000000000000000000000000000000000000000000000000000def0000");

  /** A transport that records every request and returns a fixed (or per-call) response. */
  private static final class RecordingTransport implements Transport {
    final List<Request> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicInteger calls = new AtomicInteger();
    volatile Response response = new Response(200, "{\"success\":true}");

    @Override
    public Response send(Request request) {
      calls.incrementAndGet();
      requests.add(request);
      return response;
    }
  }

  private static PoolToolReporter reporter(Transport transport, AtomicLong clockMillis) {
    return new PoolToolReporter(
        transport,
        PoolToolReporter.DEFAULT_URL,
        "POOLTOOL_API_KEY_REMOVED",
        "deadbeefcafebabe0000000000000000000000000000000000000000",
        "",
        "bean",
        "abc1234",
        0, // no rate-limit floor — most tests advance blockNo, not the clock
        clockMillis::get);
  }

  // ---------------------------------------------------------------------------------------------
  // (+) a new-block event triggers exactly one POST with the correct JSON shape
  // ---------------------------------------------------------------------------------------------

  @Test
  void newBlockTriggersExactlyOnePostWithTheCorrectJsonShape() {
    RecordingTransport t = new RecordingTransport();
    AtomicLong clock = new AtomicLong(1_000_000L);
    PoolToolReporter r = reporter(t, clock);

    r.report(12345L, 67890L, HASH, 1_753_000_000_000L);

    assertEquals(1, t.calls.get(), "exactly one POST for one new block");
    Request req = t.requests.get(0);
    assertEquals("POST", req.method());
    assertEquals(PoolToolReporter.DEFAULT_URL, req.url());
    assertEquals("application/json", req.headers().get("content-type"));
    String body = req.body();
    assertTrue(body.contains("\"apiKey\":\"POOLTOOL_API_KEY_REMOVED\""), body);
    assertTrue(
        body.contains("\"poolId\":\"deadbeefcafebabe0000000000000000000000000000000000000000\""),
        body);
    assertTrue(body.contains("\"blockNo\":12345"), body);
    assertTrue(body.contains("\"slotNo\":67890"), body);
    assertTrue(body.contains("\"blockHash\":\"" + HexFormat.of().formatHex(HASH) + "\""), body);
    assertTrue(body.contains("\"version\":\"abc1234\""), body);
    assertTrue(body.contains("\"platform\":\"bean\""), body);
    assertTrue(body.contains("\"nodeId\":\"\""), body);
    // "at" is the tip's OWN adoption instant (ISO-8601), not wall-clock "now".
    assertTrue(
        body.contains("\"at\":\"" + java.time.Instant.ofEpochMilli(1_753_000_000_000L) + "\""),
        body);
  }

  @Test
  void buildPayloadMatchesTheExactExternalScriptShape() {
    // Pins the wire contract literally: {"apiKey":...,"poolId":...,"data":{nodeId,version,at,
    // blockNo,slotNo,blockHash,platform}} — the same field set/order sendmytip.sh posts.
    String json =
        PoolToolReporter.buildPayload(
            "key1", "pool1", "node1", "plat1", "ver1", 5L, 9L, new byte[] {(byte) 0xAB, 0x01}, 0L);
    assertEquals(
        "{\"apiKey\":\"key1\",\"poolId\":\"pool1\",\"data\":{\"nodeId\":\"node1\","
            + "\"version\":\"ver1\",\"at\":\"1970-01-01T00:00:00Z\",\"blockNo\":5,\"slotNo\":9,"
            + "\"blockHash\":\"ab01\",\"platform\":\"plat1\"}}",
        json);
  }

  // ---------------------------------------------------------------------------------------------
  // (+) no duplicate POST when blockNo is unchanged
  // ---------------------------------------------------------------------------------------------

  @Test
  void noDuplicatePostWhenBlockNoIsUnchanged() {
    RecordingTransport t = new RecordingTransport();
    AtomicLong clock = new AtomicLong(0);
    PoolToolReporter r = reporter(t, clock);

    r.report(100L, 500L, HASH, 1L);
    r.report(100L, 500L, HASH, 2L); // same blockNo — e.g. re-woken with no fresh adoption
    r.report(100L, 500L, HASH, 3L);

    assertEquals(1, t.calls.get(), "unchanged blockNo must never re-POST");
  }

  @Test
  void aDifferentBlockNoPostsAgain() {
    RecordingTransport t = new RecordingTransport();
    AtomicLong clock = new AtomicLong(0);
    PoolToolReporter r = reporter(t, clock);

    r.report(100L, 500L, HASH, 1L);
    r.report(101L, 501L, HASH, 2L);

    assertEquals(2, t.calls.get(), "a genuinely new block posts again");
  }

  // ---------------------------------------------------------------------------------------------
  // (+) an HTTP failure/non-2xx is swallowed — the node keeps running, next block still attempts
  // ---------------------------------------------------------------------------------------------

  @Test
  void nonTwoXxResponseIsSwallowedAndNeverThrows() {
    RecordingTransport t = new RecordingTransport();
    t.response = new Response(401, "{\"success\":false,\"message\":\"Unauthorized.\"}");
    AtomicLong clock = new AtomicLong(0);
    PoolToolReporter r = reporter(t, clock);

    r.report(1L, 1L, HASH, 0L); // must not throw despite the 401

    assertEquals(1, t.calls.get());
  }

  @Test
  void transportExceptionIsSwallowedAndNeverThrows() {
    Transport throwing =
        req -> {
          throw new IOException("connection reset");
        };
    AtomicLong clock = new AtomicLong(0);
    PoolToolReporter r = reporter(throwing, clock);

    r.report(1L, 1L, HASH, 0L); // must not throw
  }

  @Test
  void afterAFailureTheNextDistinctBlockStillAttemptsAPost() {
    RecordingTransport t = new RecordingTransport();
    t.response = new Response(401, "unauthorized");
    AtomicLong clock = new AtomicLong(0);
    PoolToolReporter r = reporter(t, clock); // zero rate-limit floor in this fixture

    r.report(1L, 1L, HASH, 0L); // fails (401)
    r.report(2L, 2L, HASH, 0L); // a NEW block — must still attempt, not be wedged by the failure

    assertEquals(2, t.calls.get(), "a failed POST must not block the next new block's attempt");
  }

  @Test
  void repeatedFailuresBackOffAndSuppressImmediateRetriesOnNewBlocks() {
    // Real deployment: minIntervalMillis > 0, so a run of failures widens the retry floor —
    // otherwise a dead/unclaimed API key would hammer pooltool.io on every single adopted block.
    RecordingTransport t = new RecordingTransport();
    t.response = new Response(401, "unauthorized");
    AtomicLong clock = new AtomicLong(0);
    PoolToolReporter r =
        new PoolToolReporter(
            t, PoolToolReporter.DEFAULT_URL, "key", "pool", "", "bean", "v1", 1_000L, clock::get);

    r.report(1L, 1L, HASH, 0L); // attempt #1 (fails) at t=0
    clock.addAndGet(500); // only 500ms later — inside the backoff window
    r.report(2L, 2L, HASH, 0L); // new block, but still backing off ⇒ no attempt
    assertEquals(1, t.calls.get(), "still within the post-failure backoff window");

    clock.addAndGet(10_000); // well past the (bounded) backoff
    r.report(3L, 3L, HASH, 0L);
    assertEquals(2, t.calls.get(), "backoff cleared ⇒ the next new block retries");
  }

  // ---------------------------------------------------------------------------------------------
  // Construction guards
  // ---------------------------------------------------------------------------------------------

  @Test
  void blankApiKeyIsRejectedAtConstruction() {
    RecordingTransport t = new RecordingTransport();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PoolToolReporter(
                t, PoolToolReporter.DEFAULT_URL, "  ", "pool", "", "bean", "v1", 0, () -> 0L));
  }

  @Test
  void blankPoolIdIsRejectedAtConstruction() {
    RecordingTransport t = new RecordingTransport();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PoolToolReporter(
                t, PoolToolReporter.DEFAULT_URL, "key", "", "", "bean", "v1", 0, () -> 0L));
  }

  @Test
  void nullNodeIdAndPlatformFallBackToDefaults() {
    RecordingTransport t = new RecordingTransport();
    PoolToolReporter r =
        new PoolToolReporter(
            t, PoolToolReporter.DEFAULT_URL, "key", "pool", null, null, "v1", 0, () -> 0L);
    r.report(1L, 1L, HASH, 0L);
    String body = t.requests.get(0).body();
    assertTrue(body.contains("\"nodeId\":\"\""), body);
    assertTrue(body.contains("\"platform\":\"bean\""), body); // null platform ⇒ "bean" default
  }
}
