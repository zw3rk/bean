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
package com.zw3rk.bean.node.mithril;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Moves a corrupt Mithril state file aside ({@code <name>.corrupt-<UTC timestamp>}) so the owning
 * component can start empty at WARNING instead of failing construction. Plan section 2 decision 5:
 * a bad file under {@code <db>/mithril} must never stop the node booting.
 */
final class CorruptFiles {

  private static final DateTimeFormatter STAMP =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'");

  private CorruptFiles() {}

  /**
   * Renames {@code file} to a timestamped {@code .corrupt-} sibling and logs {@code cause} at
   * WARNING. Never overwrites an earlier quarantine.
   */
  static Path quarantine(System.Logger log, Path file, Throwable cause) throws IOException {
    String stamp = ZonedDateTime.now(ZoneOffset.UTC).format(STAMP);
    Path target = file.resolveSibling(file.getFileName() + ".corrupt-" + stamp);
    for (int n = 1; Files.exists(target); n++) {
      target = file.resolveSibling(file.getFileName() + ".corrupt-" + stamp + "-" + n);
    }
    Files.move(file, target);
    log.log(
        Level.WARNING,
        "mithril: "
            + file
            + " is corrupt ("
            + cause
            + "); moved to "
            + target
            + " and starting empty",
        cause);
    return target;
  }
}
