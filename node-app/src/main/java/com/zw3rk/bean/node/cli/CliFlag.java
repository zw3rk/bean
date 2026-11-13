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
package com.zw3rk.bean.node.cli;

import java.util.List;

/**
 * One documented command-line flag: the single declarative record behind {@code --help} and the
 * generated man pages. Deliberately free of any bean dependency so the man-page generator compiles
 * with plain {@code javac}.
 *
 * @param name the primary spelling, e.g. {@code --listen}
 * @param aliases further spellings the parser accepts for the same switch
 * @param arg the argument placeholder, or {@code null} for a boolean switch
 * @param dflt the default, as prose; {@code null} when there is none worth stating
 * @param env the {@code BEAN_*} environment variable that presets it, or {@code null}
 * @param section the man-page grouping, e.g. {@code NETWORK}
 * @param deprecated true for a legacy spelling kept for compatibility
 * @param description one paragraph
 */
public record CliFlag(
    String name,
    List<String> aliases,
    String arg,
    String dflt,
    String env,
    String section,
    boolean deprecated,
    String description) {

  /** A flag with no aliases, environment variable or deprecation. */
  public static CliFlag of(
      String section, String name, String arg, String dflt, String description) {
    return new CliFlag(name, List.of(), arg, dflt, null, section, false, description);
  }

  public CliFlag env(String variable) {
    return new CliFlag(name, aliases, arg, dflt, variable, section, deprecated, description);
  }

  public CliFlag alias(String... more) {
    return new CliFlag(name, List.of(more), arg, dflt, env, section, deprecated, description);
  }

  public CliFlag asDeprecated() {
    return new CliFlag(name, aliases, arg, dflt, env, section, true, description);
  }

  /** Every spelling the parser accepts: the name, then the aliases. */
  public List<String> spellings() {
    var all = new java.util.ArrayList<String>();
    all.add(name);
    all.addAll(aliases);
    return List.copyOf(all);
  }
}
