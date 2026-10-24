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
package com.zw3rk.bean.plutus.uplc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Single owner of cost-model classpath resource reads — the policy previously triplicated in {@link
 * CostModel}, {@link BuiltinCostModel}, and {@link CostModelFromFlat}.
 */
final class CostModelResources {

  private CostModelResources() {}

  /**
   * Read a classpath resource as UTF-8.
   *
   * @param resource the resource path, resolved against this package exactly as {@code
   *     CostModel.class.getResourceAsStream} resolves it
   * @return the resource's UTF-8 text
   * @throws IllegalStateException if the resource is missing or unreadable
   */
  static String read(String resource) {
    try (InputStream in = CostModelResources.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("cost-model resource not found: " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException ex) {
      throw new IllegalStateException("failed to read cost-model resource " + resource, ex);
    }
  }
}
