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
package com.zw3rk.bean.testkit.cbordataset;

import java.nio.file.Path;

/**
 * One {@code *.input.cbor} of the corpus. What bean must do follows from the directory holding it
 * (CBD rule 4): {@code valid} means accept, every {@code invalid-zap-N} means reject.
 *
 * @param rule the CDDL rule
 * @param category {@code valid} or {@code invalid-zap-N}
 * @param name the file name without {@code .input.cbor}
 */
public record Sample(String rule, String category, String name, Path input) {

  /** {@code <rule>/<category>/<name>}, the id the dataset's report and the ratchet use. */
  public String id() {
    return rule + "/" + category + "/" + name;
  }

  /** Whether the Haskell decoder accepts this sample. */
  public boolean valid() {
    return category.equals("valid") || category.equals("manual-valid");
  }

  /** The reference re-encoding beside a valid sample. */
  public Path expected() {
    return input.resolveSibling(name + ".expected.cbor");
  }
}
