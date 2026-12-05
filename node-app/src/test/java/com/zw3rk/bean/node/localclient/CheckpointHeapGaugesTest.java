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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The checkpoint heap gauges render one gauge per tracked structure. */
final class CheckpointHeapGaugesTest {

  @Test
  void renderEmitsOneGaugePerStructure() {
    CheckpointHeapGauges.Snapshot s =
        new CheckpointHeapGauges.Snapshot(9_500_000, 9_400_000, 800_000, 790_000, 12, 12, 3, 3,
            1_000, 1_000, 197_833_548L, 1);
    String text = CheckpointHeapGauges.render(s);
    assertTrue(
        text.contains("bean_checkpoint_live_indexed_outputs 9500000\n"), text);
    assertTrue(
        text.contains("bean_checkpoint_settled_indexed_outputs 9400000\n"), text);
    assertTrue(text.contains("bean_checkpoint_live_credentials 800000\n"), text);
    assertTrue(text.contains("bean_checkpoint_settled_credentials 790000\n"), text);
    assertTrue(text.contains("bean_checkpoint_live_tabled_proposals 12\n"), text);
    assertTrue(text.contains("bean_checkpoint_settled_tabled_proposals 12\n"), text);
    assertTrue(text.contains("bean_checkpoint_live_drep_delegs 3\n"), text);
    assertTrue(text.contains("bean_checkpoint_settled_drep_delegs 3\n"), text);
    assertTrue(text.contains("bean_checkpoint_live_registered_dreps 1000\n"), text);
    assertTrue(text.contains("bean_checkpoint_settled_registered_dreps 1000\n"), text);
    assertTrue(text.contains("bean_checkpoint_resumable_slot 197833548\n"), text);
    assertTrue(text.contains("bean_checkpoint_checkpointer_armed 1\n"), text);
    assertEquals(13, text.split("# TYPE ").length - 1);
  }

  @Test
  void emptySnapshotDisarmsTheCheckpointer() {
    String text = CheckpointHeapGauges.render(CheckpointHeapGauges.Snapshot.empty());
    assertTrue(text.contains("bean_checkpoint_resumable_slot -1\n"), text);
    assertTrue(text.contains("bean_checkpoint_checkpointer_armed 0\n"), text);
  }
}
