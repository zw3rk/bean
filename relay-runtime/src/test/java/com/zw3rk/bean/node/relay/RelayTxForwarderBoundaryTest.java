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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Pins the relay's narrow transaction wire-size dependency. */
final class RelayTxForwarderBoundaryTest {

  private static final String FORWARDER_SOURCE =
      "src/main/java/com/zw3rk/bean/node/relay/RelayTxForwarder.java";

  @Test
  void dependsOnTheNeutralWireSizeHelperNotTheWholeCodec() throws IOException {
    String source = Files.readString(findSource());
    assertFalse(
        source.contains(
            "import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;"),
        "RelayTxForwarder must not depend on the whole TxSubmission2 codec for one calculation");
    assertTrue(
        source.contains(
            "import com.zw3rk.bean.network.protocols.txsubmission2"
                + ".TxSubmission2WireSizes;"),
        "RelayTxForwarder uses the neutral wire-size helper");
  }

  private static Path findSource() {
    return Stream.of(Path.of(FORWARDER_SOURCE), Path.of("relay-runtime").resolve(FORWARDER_SOURCE))
        .filter(Files::isRegularFile)
        .findFirst()
        .orElseThrow(() -> new AssertionError("cannot locate " + FORWARDER_SOURCE));
  }
}
