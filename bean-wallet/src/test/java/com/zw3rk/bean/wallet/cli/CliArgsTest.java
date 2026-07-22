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
package com.zw3rk.bean.wallet.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Positive + negative tests for the flag parser behind the bean-wallet CLI. */
class CliArgsTest {

  @Test
  void value_returns_flag_argument() {
    CliArgs a = new CliArgs(new String[] {"--socket", "/tmp/x.sock", "--magic", "164"});
    assertEquals("/tmp/x.sock", a.value("--socket", null));
    assertEquals("164", a.value("--magic", null));
  }

  @Test
  void value_returns_default_when_absent() {
    CliArgs a = new CliArgs(new String[] {"--socket", "/tmp/x.sock"});
    assertEquals("fallback", a.value("--missing", "fallback"));
  }

  @Test
  void has_detects_bare_flags() {
    CliArgs a = new CliArgs(new String[] {"--dry-run", "--socket", "s"});
    assertTrue(a.has("--dry-run"));
    assertFalse(a.has("--verbose"));
  }

  @Test
  void require_throws_with_flag_name_when_missing() {
    CliArgs a = new CliArgs(new String[] {"--socket", "s"});
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> a.require("--amount"));
    assertTrue(e.getMessage().contains("--amount"), "message names the missing flag");
  }

  @Test
  void longValue_parses_and_defaults() {
    CliArgs a = new CliArgs(new String[] {"--amount", "2000000"});
    assertEquals(2_000_000L, a.longValue("--amount"));
    assertEquals(200_000L, a.longValue("--fee", 200_000L));
  }

  @Test
  void longValue_rejects_non_numeric_with_flag_name() {
    CliArgs a = new CliArgs(new String[] {"--amount", "two-ada"});
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> a.longValue("--amount"));
    assertTrue(e.getMessage().contains("--amount"), "message names the malformed flag");
  }

  @Test
  void longValueOptional_is_empty_when_absent() {
    CliArgs a = new CliArgs(new String[] {"--amount", "2000000"});
    assertTrue(a.longValueOptional("--fee").isEmpty(), "no --fee given -> empty, not a default");
  }

  @Test
  void longValueOptional_carries_the_value_when_present() {
    CliArgs a = new CliArgs(new String[] {"--fee", "250000"});
    assertEquals(250_000L, a.longValueOptional("--fee").getAsLong());
  }

  @Test
  void longValueOptional_rejects_non_numeric_with_flag_name() {
    CliArgs a = new CliArgs(new String[] {"--fee", "cheap"});
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> a.longValueOptional("--fee"));
    assertTrue(e.getMessage().contains("--fee"), "message names the malformed flag");
  }

  @Test
  void intValue_parses() {
    CliArgs a = new CliArgs(new String[] {"--count", "4"});
    assertEquals(4, a.intValue("--count"));
  }

  @Test
  void intValue_with_default_parses_and_defaults() {
    CliArgs a = new CliArgs(new String[] {"--chains", "3"});
    assertEquals(3, a.intValue("--chains", 1));
    assertEquals(1, a.intValue("--missing", 1), "absent flag falls back to the default");
  }

  @Test
  void doubleValue_parses_fractional_and_integral() {
    CliArgs a = new CliArgs(new String[] {"--rate", "0.5"});
    assertEquals(0.5, a.doubleValue("--rate"));
    CliArgs whole = new CliArgs(new String[] {"--rate", "10"});
    assertEquals(10.0, whole.doubleValue("--rate"));
  }

  @Test
  void doubleValue_throws_with_flag_name_when_missing() {
    CliArgs a = new CliArgs(new String[] {"--socket", "s"});
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> a.doubleValue("--rate"));
    assertTrue(e.getMessage().contains("--rate"), "message names the missing flag");
  }

  @Test
  void doubleValue_rejects_non_numeric_with_flag_name() {
    CliArgs a = new CliArgs(new String[] {"--rate", "fast"});
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> a.doubleValue("--rate"));
    assertTrue(e.getMessage().contains("--rate"), "message names the malformed flag");
  }

  @Test
  void trailing_flag_without_value_is_not_a_value() {
    // "--to" is the last token: there is no value for it, so require must throw
    // rather than silently consuming nothing or another flag.
    CliArgs a = new CliArgs(new String[] {"--to"});
    assertThrows(IllegalArgumentException.class, () -> a.require("--to"));
  }
}
