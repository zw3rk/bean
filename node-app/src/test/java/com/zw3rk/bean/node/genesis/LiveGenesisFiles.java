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

/**
 * The live magic-164 genesis files (2026-10-18 respin): iohk-nix {@code
 * d68984be9f18e8a17afed32adf43a0e7cf7ecd70}, {@code cardano-lib/leios/}. The repo's {@code
 * leios-164-*} fixtures are the abandoned 2026-09-07 chain, not these.
 */
final class LiveGenesisFiles {

  static final String DIR = "/genesis/live-d68984be/";

  private LiveGenesisFiles() {}

  static String text(String name) throws IOException {
    return new String(bytes(DIR + name), StandardCharsets.UTF_8);
  }

  static byte[] bytes(String resource) throws IOException {
    try (InputStream in = LiveGenesisFiles.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + resource);
      }
      return in.readAllBytes();
    }
  }
}
