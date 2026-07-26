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
package com.zw3rk.bean.observability.jfr;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Pins the stable JFR vocabulary shared by the node and external performance tools. */
final class BeanEventNamesTest {

  @Test
  void exposesTheCanonicalBeanEventVocabulary() {
    assertEquals("bean.block.Noticed", BeanEventNames.BLOCK_NOTICED);
    assertEquals("bean.block.Requested", BeanEventNames.BLOCK_REQUESTED);
    assertEquals("bean.block.Fetched", BeanEventNames.BLOCK_FETCHED);
    assertEquals("bean.block.Validated", BeanEventNames.BLOCK_VALIDATED);
    assertEquals("bean.block.Adopted", BeanEventNames.BLOCK_ADOPTED);
    assertEquals("bean.block.Announced", BeanEventNames.BLOCK_ANNOUNCED);
    assertEquals("bean.stage.Stage", BeanEventNames.STAGE);
    assertEquals("bean.mux.Sdu", BeanEventNames.MUX_SDU);
    assertEquals("bean.mempool.Tx", BeanEventNames.MEMPOOL_TX);
    assertEquals("bean.forge.Leadership", BeanEventNames.FORGE_LEADERSHIP);
    assertEquals("bean.forge.Forged", BeanEventNames.FORGE_FORGED);
  }
}
