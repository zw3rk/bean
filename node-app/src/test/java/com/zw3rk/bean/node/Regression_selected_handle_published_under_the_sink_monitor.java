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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The Leios vote pulse is about to become a second, off-follow-thread caller of {@link
 * MultiForkUtxoSink#selectedHandle()}. {@link MultiForkUtxoSink} documents its backing map as
 * single-writer with no internal synchronization; every mutator is already {@code synchronized}
 * for exactly that reason. {@code selectedHandle()} was the one reader left outside the monitor,
 * safe only because its sole caller (Gate B) ran on the same follow thread as the mutators. A
 * second caller on a different thread makes that a data race. This test pins the concurrency
 * contract by reflection so a future edit cannot silently drop the {@code synchronized} keyword.
 */
class Regression_selected_handle_published_under_the_sink_monitor {

  @Test
  @DisplayName("selectedHandle() is synchronized so the vote pulse can read it off the follow thread")
  void selectedHandleIsSynchronized() throws NoSuchMethodException {
    int modifiers = MultiForkUtxoSink.class.getMethod("selectedHandle").getModifiers();
    assertTrue(Modifier.isSynchronized(modifiers), "selectedHandle() must be synchronized");
  }
}
