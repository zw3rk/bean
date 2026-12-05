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
package com.zw3rk.bean.node.genesis;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds rc-2026w49 dijkstra-genesis documents from the synthetic rc-2026w42 fixture: the renamed
 * multi-asset key and the 369-value {@code plutusV4CostModel} of the re-tagged release
 * (ouroboros-leios {@code f29ddfb0e}, cardano-ledger {@code 7e72138b4}), taken from the vendored
 * upstream document {@code /genesis/musashi-w49/dijkstra-genesis.json}.
 */
public final class W49GenesisFixtures {

  private static final Pattern V4_MODEL =
      Pattern.compile("\"plutusV4CostModel\"\\s*:\\s*\\[[^\\]]*\\]");

  private W49GenesisFixtures() {}

  /** The W42 synthetic fixture as a W49 document: renamed key, 369-value PlutusV4 cost model. */
  public static String fromW42Synthetic(String w42Json) throws IOException {
    Matcher upstream = V4_MODEL.matcher(resource("/genesis/musashi-w49/dijkstra-genesis.json"));
    if (!upstream.find()) {
      throw new IllegalStateException("the upstream fixture has no plutusV4CostModel");
    }
    return V4_MODEL
        .matcher(
            w42Json.replace("refInputsCostPerMultiAssetPolicy", "refInputsCostPerMultiAssetByte"))
        .replaceFirst(Matcher.quoteReplacement(upstream.group()));
  }

  static String resource(String name) throws IOException {
    try (InputStream in = W49GenesisFixtures.class.getResourceAsStream(name)) {
      return new String(Objects.requireNonNull(in, name).readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
