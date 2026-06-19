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
package com.zw3rk.bean.index;

import java.util.Arrays;
import java.util.Objects;

/**
 * A script the index has seen, keyed by its hash — the body of Kupo's {@code GET /scripts/&#123;hash&#125;}
 * response {@code &#123;language, script&#125;} (ADR-0011, Tier&nbsp;1). The {@code language} string matches
 * Kupo's wire vocabulary: {@code native}, {@code plutus:v1}, {@code plutus:v2}, {@code plutus:v3}.
 * {@code bytes} is the raw script CBOR (the flat Plutus script, or the native-script CBOR).
 */
public record ScriptEntry(String language, byte[] bytes) {

  public static final String NATIVE = "native";
  public static final String PLUTUS_V1 = "plutus:v1";
  public static final String PLUTUS_V2 = "plutus:v2";
  public static final String PLUTUS_V3 = "plutus:v3";

  public ScriptEntry {
    Objects.requireNonNull(language, "language");
    Objects.requireNonNull(bytes, "bytes");
    bytes = bytes.clone();
  }

  /** The raw script bytes. <b>Returns a copy.</b> */
  @Override
  public byte[] bytes() {
    return bytes.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof ScriptEntry s && language.equals(s.language) && Arrays.equals(bytes, s.bytes);
  }

  @Override
  public int hashCode() {
    return 31 * language.hashCode() + Arrays.hashCode(bytes);
  }

  @Override
  public String toString() {
    return "ScriptEntry[" + language + ", " + bytes.length + "B]";
  }
}
