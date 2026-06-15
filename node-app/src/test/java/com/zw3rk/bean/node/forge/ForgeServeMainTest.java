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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * The forge's {@code protocol_version} major is chain-specific (it must equal the network's enacted
 * major) — so unlike the fixed bean fingerprint minor it is a named default, overridable per
 * network (Preview/Preprod/mainnet) via a system property.
 */
final class ForgeServeMainTest {

  @Test
  void forgeProtocolMajorDefaultsToTheDevnetBootstrap() {
    String prev = System.getProperty(ForgeServeMain.FORGE_PROTOCOL_MAJOR_PROP);
    System.clearProperty(ForgeServeMain.FORGE_PROTOCOL_MAJOR_PROP);
    try {
      assertEquals(9, ForgeServeMain.DEFAULT_FORGE_PROTOCOL_MAJOR, "Conway devnet bootstrap major");
      assertEquals(
          ForgeServeMain.DEFAULT_FORGE_PROTOCOL_MAJOR,
          ForgeServeMain.forgeProtocolMajor(),
          "an unset property forges at the devnet default");
    } finally {
      if (prev != null) {
        System.setProperty(ForgeServeMain.FORGE_PROTOCOL_MAJOR_PROP, prev);
      }
    }
  }

  @Test
  void forgeProtocolMajorIsOverridableForRealNetworks() {
    String prev = System.getProperty(ForgeServeMain.FORGE_PROTOCOL_MAJOR_PROP);
    System.setProperty(ForgeServeMain.FORGE_PROTOCOL_MAJOR_PROP, "11");
    try {
      assertEquals(
          11,
          ForgeServeMain.forgeProtocolMajor(),
          "the -D override sets the forge major (e.g. a network's enacted major)");
    } finally {
      if (prev == null) {
        System.clearProperty(ForgeServeMain.FORGE_PROTOCOL_MAJOR_PROP);
      } else {
        System.setProperty(ForgeServeMain.FORGE_PROTOCOL_MAJOR_PROP, prev);
      }
    }
  }
}
