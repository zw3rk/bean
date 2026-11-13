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
 * One user-facing command: its flags plus the prose the man page and {@code --help} are built
 * from.
 *
 * @param page the man page base name, e.g. {@code bean-node} (written as {@code bean-node.1})
 * @param mainClass the fully qualified main class
 * @param summary the NAME line after the dash
 * @param description the DESCRIPTION paragraphs, blank-line separated
 * @param sectionOrder the order of the option groups; a flag's section must be listed here
 * @param flags every flag the parser accepts
 * @param files FILES entries as {@code "path|description"}
 * @param exitStatus EXIT STATUS entries as {@code "code|description"}
 * @param seeAlso other page names, e.g. {@code bean-turbo-sync(1)}
 * @param systemProperties true when the {@code -D} property tables belong on this page
 */
public record CliTool(
    String page,
    String mainClass,
    String summary,
    String description,
    List<String> sectionOrder,
    List<CliFlag> flags,
    List<String> files,
    List<String> exitStatus,
    List<String> seeAlso,
    boolean systemProperties) {

  /** The {@code --help} text: usage line, then every flag grouped by section. */
  public String helpText() {
    var sb = new StringBuilder();
    sb.append(page).append(" - ").append(summary).append("\n\nUsage: ").append(page);
    sb.append(" [OPTIONS]\n");
    for (String section : sectionOrder) {
      var in = flags.stream().filter(f -> f.section().equals(section)).toList();
      if (in.isEmpty()) {
        continue;
      }
      sb.append('\n').append(section).append(":\n");
      for (CliFlag f : in) {
        sb.append("  ").append(String.join(", ", f.spellings()));
        if (f.arg() != null) {
          sb.append(' ').append(f.arg());
        }
        sb.append('\n');
      }
    }
    sb.append("\nSee ").append(page).append("(1) for the description of every option.\n");
    return sb.toString();
  }
}
