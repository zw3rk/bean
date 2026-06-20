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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.sentry.event.BloomFilter;
import com.zw3rk.bean.sentry.event.ClaimRequest;
import com.zw3rk.bean.sentry.event.ClaimResponse;
import com.zw3rk.bean.sentry.event.ClaimResponse.ClaimResult;
import com.zw3rk.bean.sentry.event.ClaimResponse.Decision;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An in-memory {@link CoordinatorClient} for tests — simulates the real coordinator's global dedup:
 * the FIRST claim of an id returns {@code UPLOAD} (with a {@code stub://} URL) and records it as
 * known; later claims of the same id return {@code SKIP}. Shared across two sentry instances it
 * proves "captured once, skipped everywhere". Records puts + claims for assertions. Thread-safe.
 */
final class StubCoordinatorClient implements CoordinatorClient {

  private final Map<String, Boolean> known =
      new ConcurrentHashMap<>(); // "<network>/<idhex>" -> stored
  final Map<String, byte[]> puts = new ConcurrentHashMap<>(); // url -> body bytes
  final List<String> claimedIds = new ArrayList<>(); // idhex, in claim order

  @Override
  public synchronized Optional<BloomFilter> fetchBloom(String network, long haveGeneration) {
    // Reflect the current known-set as a fresh bloom (generation = size+1), so a refresh teaches
    // the
    // sentry what to skip without a claim.
    BloomFilter.Builder b = BloomFilter.builder(1 << 16, 7, known.size() + 1L);
    for (String key : known.keySet()) {
      if (key.startsWith(network + "/")) {
        b.add(HexFormat.of().parseHex(key.substring(network.length() + 1)));
      }
    }
    return Optional.of(b.build());
  }

  @Override
  public synchronized ClaimResponse claim(ClaimRequest request) {
    List<ClaimResult> results = new ArrayList<>();
    for (ClaimRequest.ClaimItem item : request.items()) {
      String hex = HexFormat.of().formatHex(item.id());
      claimedIds.add(hex);
      String key = request.network() + "/" + hex;
      if (known.putIfAbsent(key, Boolean.TRUE) == null) {
        results.add(
            new ClaimResult(item.id(), Decision.UPLOAD, "stub://put/" + key, 9_999_999_999L));
      } else {
        results.add(new ClaimResult(item.id(), Decision.SKIP, "", 0));
      }
    }
    return new ClaimResponse(results);
  }

  @Override
  public void putBody(String presignedUrl, byte[] body) {
    puts.put(presignedUrl, body.clone());
  }
}
