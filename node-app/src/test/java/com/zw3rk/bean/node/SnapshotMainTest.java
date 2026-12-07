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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** AD32: a flag with no value is a usage error, not a raw ArrayIndexOutOfBoundsException. */
final class SnapshotMainTest {

  /** (-) A trailing flag throws IllegalArgumentException naming the flag and the usage. */
  @Test
  void ad32ATrailingFlagIsAUsageError() throws Exception {
    for (String flag : new String[] {"--network", "--db", "--artifact"}) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class, () -> SnapshotMain.main(new String[] {flag}), flag);
      assertTrue(e.getMessage().contains(flag + " needs a value"), e.getMessage());
      assertTrue(e.getMessage().contains("usage:"), e.getMessage());
    }
  }

  /** (+, regression) A present value is returned; an unknown flag is still rejected. */
  @Test
  void ad32AValueIsReadAndUnknownFlagsStillFail() {
    assertEquals("db/x", SnapshotMain.value(new String[] {"--db", "db/x"}, 0));
    assertThrows(
        IllegalArgumentException.class, () -> SnapshotMain.main(new String[] {"--bogus"}));
  }
}
