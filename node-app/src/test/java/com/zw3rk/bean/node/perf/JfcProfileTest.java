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
package com.zw3rk.bean.node.perf;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import jdk.jfr.Configuration;
import org.junit.jupiter.api.Test;

/**
 * The bundled JFR profiles parse as valid {@link Configuration}s and enable the bean events as
 * intended (lode/plan/live-performance-framework.md §8 B6): both enable the block/stage events; the
 * live profile keeps the high-frequency {@code bean.mux.Sdu} OFF while forensic turns it ON.
 */
final class JfcProfileTest {

  private static Map<String, String> settings(String resource) throws Exception {
    try (InputStream in = JfcProfileTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, "missing JFR profile resource " + resource);
      return Configuration.create(new InputStreamReader(in, StandardCharsets.UTF_8)).getSettings();
    }
  }

  @Test
  void liveProfileEnablesBeanEventsButNotMuxSdu() throws Exception {
    Map<String, String> s = settings("/jfr/bean-live.jfc");
    assertEquals("true", s.get("bean.block.Adopted#enabled"));
    assertEquals("true", s.get("bean.block.Noticed#enabled"));
    assertEquals("true", s.get("bean.stage.Stage#enabled"));
    assertEquals("true", s.get("bean.forge.Forged#enabled"));
    assertEquals("true", s.get("jdk.GCPhasePause#enabled"));
    assertEquals("false", s.get("bean.mux.Sdu#enabled"), "mux SDU is off in the live profile");
  }

  @Test
  void forensicProfileEnablesEverythingIncludingMuxSdu() throws Exception {
    Map<String, String> s = settings("/jfr/bean-forensic.jfc");
    assertEquals("true", s.get("bean.block.Adopted#enabled"));
    assertEquals("true", s.get("bean.stage.Stage#enabled"));
    assertEquals("true", s.get("bean.mux.Sdu#enabled"), "mux SDU is on in the forensic profile");
    assertEquals("true", s.get("jdk.ObjectAllocationSample#enabled"));
  }
}
