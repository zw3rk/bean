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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.AdmissionMode;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** AD51: the stub node's option parser reports argument errors instead of crashing. */
final class LocalNodeMainArgsAd51Test {

  /** (+) valid options parse; defaults hold when absent. */
  @Test
  void ad51ValidOptionsParse() {
    LocalNodeMain.Options o =
        LocalNodeMain.parseArgs(
            new String[] {"--socket", "s.sock", "--magic", "764824073", "--admission-mode", "lenient"},
            AdmissionMode.STRICT);
    assertEquals(Path.of("s.sock"), o.socket());
    assertEquals(764824073L, o.magic());
    assertEquals(AdmissionMode.LENIENT, o.admissionMode());
    LocalNodeMain.Options d = LocalNodeMain.parseArgs(new String[0], AdmissionMode.STRICT);
    assertEquals(2L, d.magic());
    assertEquals(AdmissionMode.STRICT, d.admissionMode());
  }

  /** (-) and regression AD51: a missing value or a non-numeric magic is an argument error. */
  @Test
  void ad51MissingOrMalformedValuesAreArgumentErrors() {
    for (String opt : new String[] {"--socket", "--magic", "--admission-mode"}) {
      assertThrows(
          IllegalArgumentException.class,
          () -> LocalNodeMain.parseArgs(new String[] {opt}, AdmissionMode.STRICT),
          opt);
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> LocalNodeMain.parseArgs(new String[] {"--magic", "abc"}, AdmissionMode.STRICT));
    assertThrows(
        IllegalArgumentException.class,
        () -> LocalNodeMain.parseArgs(new String[] {"--bogus"}, AdmissionMode.STRICT));
  }
}
