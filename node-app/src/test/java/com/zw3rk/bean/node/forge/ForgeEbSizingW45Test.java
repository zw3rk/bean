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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.ForgeEbSizing.NetworkConfig;
import com.zw3rk.bean.node.forge.ForgeEbSizing.Resolution;
import com.zw3rk.bean.node.forge.ForgeEbSizing.Upstream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The rc-2026w45 node-config keys, and the unchanged SHADOW-by-default resolution. */
final class ForgeEbSizingW45Test {

  private static NetworkConfig net(String section) {
    return ForgeEbSizing.parse("{\"LeiosAdaptiveEndorsements\": " + section + "}", "test");
  }

  @Test
  void decreaseIncreaseAndMinScaleAreRead() {
    NetworkConfig n = net("{\"Decrease\": 0.5, \"Increase\": 0.05, \"MinScale\": 0.2}");
    assertTrue(n.enabled());
    assertEquals(new LeiosAdaptiveEndorsements.Config(0.5, 0.05, 0.2), n.config());
    assertEquals(LeiosAdaptiveEndorsements.Config.DEFAULT, net("{\"Enabled\": true}").config());
  }

  @Test
  void theW44KeysAreIgnoredAndNoLongerRefuseBoot() {
    NetworkConfig n =
        net("{\"GainP\": \"x\", \"Attack\": 0.3, \"Release\": 0.3, \"AliveWindow\": 2.5}");
    assertTrue(n.enabled());
    assertEquals(LeiosAdaptiveEndorsements.Config.DEFAULT, n.config());
  }

  @Test
  void aMalformedW45SectionStillRefuses() {
    for (String section :
        new String[] {
          "true", "{\"Enabled\": \"yes\"}", "{\"Decrease\": \"0.8\"}", "{\"MinScale\": true}"
        }) {
      IllegalArgumentException e =
          assertThrows(IllegalArgumentException.class, () -> net(section), section);
      assertTrue(e.getMessage().contains("refuses"), e.getMessage());
    }
  }

  @Test
  void shadowStaysTheDefaultAndTheOverridesReachTheConstants() {
    NetworkConfig n = net("{\"Enabled\": true, \"Decrease\": 0.5}");
    Resolution r = ForgeEbSizing.resolve(null, n, List.of(), k -> null);
    assertEquals(Upstream.SHADOW, r.upstream());
    assertEquals("protocol", r.sizing());
    assertTrue(r.overridesNetwork());
    assertEquals(0.5, r.config().decrease(), 0.0);
    assertEquals(
        Upstream.APPLY, ForgeEbSizing.resolve("upstream", n, List.of(), k -> null).upstream());
    Resolution o =
        ForgeEbSizing.resolve(
            null,
            n,
            List.of(),
            Map.of(LeiosAdaptiveEndorsements.Config.OVERRIDE_PREFIX + "minScale", "0.3")::get);
    assertEquals(new LeiosAdaptiveEndorsements.Config(0.5, 0.02, 0.3), o.config());
    assertEquals(
        Upstream.OFF,
        ForgeEbSizing.resolve(null, net("{\"Enabled\": false}"), List.of(), k -> null).upstream());
  }
}
