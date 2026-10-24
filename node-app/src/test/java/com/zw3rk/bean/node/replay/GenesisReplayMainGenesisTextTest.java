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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The replay reads a genesis file as plain text, or gunzipped when it ends in {@code .gz}. */
final class GenesisReplayMainGenesisTextTest {

  @Test
  void aGzFileIsGunzippedAndAPlainFileIsReadAsIs(@TempDir Path dir) throws IOException {
    String json = "{\"protocolConsts\": {\"protocolMagic\": 764824073}, \"é\": 1}";
    Path plain = dir.resolve("byron.json");
    Files.writeString(plain, json, StandardCharsets.UTF_8);
    Path gz = dir.resolve("byron.json.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(gz))) {
      out.write(json.getBytes(StandardCharsets.UTF_8));
    }
    assertEquals(json, GenesisReplayMain.readGenesisText(plain));
    assertEquals(json, GenesisReplayMain.readGenesisText(gz));
  }
}
