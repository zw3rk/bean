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
package com.zw3rk.bean.sentry.forktracker;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The block tree built from observed headers (design §9). A <b>fork</b> is a common ancestor with
 * two distinct children — a chain split: two valid blocks extending the same parent. Adding a
 * header whose parent already has a different child surfaces a {@code fork_created}. Duplicate
 * sightings of the same block (from many sensors) are folded; the genesis-successor's empty parent
 * is ignored.
 *
 * <p>Not thread-safe — the fork-tracker replays the event feed on a single thread.
 */
public final class BlockDag {

  /** A block in the tree. */
  public record Node(String hash, String prevHash, long slot, long blockNo) {}

  private final String network;
  private final Map<String, Node> byHash = new HashMap<>();
  private final Map<String, List<String>> childrenOf =
      new HashMap<>(); // prevHash hex -> child hashes
  private final Set<String> reportedForks = new HashSet<>();

  /** A DAG for <em>one</em> network's blocks — networks must never share a tree. */
  public BlockDag(String network) {
    this.network = network;
  }

  /**
   * Record a header; returns a {@code fork_created} event the first time its parent gains a second
   * distinct child.
   */
  public Optional<ForkEvent> addHeader(byte[] hash, byte[] prevHash, long slot, long blockNo) {
    String h = HexFormat.of().formatHex(hash);
    if (byHash.containsKey(h)) {
      return Optional.empty(); // already seen this block (a re-sighting from another sensor)
    }
    String parent = HexFormat.of().formatHex(prevHash);
    byHash.put(h, new Node(h, parent, slot, blockNo));
    if (prevHash.length == 0) {
      return Optional.empty(); // genesis successor — no real parent to fork at
    }
    List<String> siblings = childrenOf.computeIfAbsent(parent, k -> new ArrayList<>());
    siblings.add(h);
    if (siblings.size() >= 2 && reportedForks.add(parent)) {
      return Optional.of(
          ForkEvent.forkCreated(network, parent, List.copyOf(siblings), slot, blockNo));
    }
    return Optional.empty();
  }

  /** Number of distinct blocks in the tree. */
  public int size() {
    return byHash.size();
  }
}
