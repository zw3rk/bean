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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Fast sync plan W1 (lode/plan/2026-10-07-fast-sync-node-default.md, section 6): the node's
 * multi-peer header pipeline depth defaults to 16 (the fast path); depth 1 stays reachable by the
 * flag as the backup; the library builder default stays 1.
 */
class NodeConfigPipelineDepthDefaultTest {

  @Test
  void omittedFlagGivesTheFastDepth() {
    NodeConfig c = NodeConfig.parse(new String[] {"--network", "preview"});
    assertEquals(16, c.followPipelineDepth(), "omitted flag selects the fast path (depth 16)");
  }

  @Test
  void depthOneStaysReachableAsTheBackup() {
    NodeConfig c = NodeConfig.parse(new String[] {"--follow-pipeline-depth", "1"});
    assertEquals(1, c.followPipelineDepth(), "the flag still selects the synchronous loop");
  }

  @Test
  void depthRangeIsUnchanged() {
    assertThrows(
        RuntimeException.class,
        () -> NodeConfig.parse(new String[] {"--follow-pipeline-depth", "0"}));
    assertThrows(
        RuntimeException.class,
        () -> NodeConfig.parse(new String[] {"--follow-pipeline-depth", "1025"}));
  }

  @Test
  void libraryBuilderDefaultStaysOne() {
    assertEquals(
        1,
        MultiPeerConfig.defaults().pipelineDepth(),
        "MultiPeerConfig.Builder keeps depth 1: unit-test fixtures stay synchronous");
  }
}
