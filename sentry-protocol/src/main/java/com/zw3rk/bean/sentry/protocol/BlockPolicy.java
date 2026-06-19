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

/**
 * The block-body fetch policy (design §4.2): which followed block bodies to pull via BlockFetch. The
 * {@code block_header_seen} observation is always emitted regardless; this only governs body
 * bandwidth.
 */
public record BlockPolicy(Mode mode) {

  public enum Mode {
    /** Never fetch bodies. */
    HEADERS_ONLY,
    /** Fetch each new block body from the first peer to announce it (the default). */
    BODY_FIRST_PEER,
    /** As first-peer, also covering competing-branch headers in the recent fork window. */
    BODY_ALL_COMPETING,
    /** Fetch every body learned, from every peer (timing-grade, high bandwidth). */
    BODY_AGGRESSIVE
  }

  public static BlockPolicy headersOnly() {
    return new BlockPolicy(Mode.HEADERS_ONLY);
  }

  public static BlockPolicy bodyFirstPeer() {
    return new BlockPolicy(Mode.BODY_FIRST_PEER);
  }

  public static BlockPolicy bodyAllCompeting() {
    return new BlockPolicy(Mode.BODY_ALL_COMPETING);
  }

  public static BlockPolicy bodyAggressive() {
    return new BlockPolicy(Mode.BODY_AGGRESSIVE);
  }

  /**
   * Whether to fetch the body for {@code blockHash}. {@code seenBlocks} dedups so a distinct block
   * is fetched once across peers; may record {@code blockHash} as a side-effect.
   */
  public boolean fetchBody(byte[] blockHash, SeenCache seenBlocks) {
    return switch (mode) {
      case HEADERS_ONLY -> false;
      case BODY_FIRST_PEER, BODY_ALL_COMPETING -> seenBlocks.markIfNew(blockHash);
      case BODY_AGGRESSIVE -> true;
    };
  }
}
