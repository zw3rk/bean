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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD184 follow-up: the cleanup after a failed write must delete only a file this call created. A
 * {@code CREATE_NEW} refusal means the entry at the path is someone else's (a racing keygen's key,
 * possibly registered on chain) and must survive.
 */
final class Regression_zd184_create_new_refusal_keeps_the_entry {

  private static LeiosOperatorBlsKey key() {
    return new LeiosOperatorBlsKey(BigInteger.valueOf(12345));
  }

  /** (-) A dangling link passes the exists check; CREATE_NEW refuses it; it must survive. */
  @Test
  void aRefusedCreateNewDoesNotDeleteTheExistingEntry(@TempDir Path dir) throws Exception {
    Path path = dir.resolve("bls.skey");
    Files.createSymbolicLink(path, dir.resolve("elsewhere"));
    assertThrows(FileAlreadyExistsException.class, () -> key().writeTo(path));
    assertTrue(Files.exists(path, LinkOption.NOFOLLOW_LINKS), "the existing entry survives");
  }

  /** (+) A write failure after our own creation still removes the partial file. */
  @Test
  void aWriteFailureAfterCreationRemovesThePartialFile(@TempDir Path dir) {
    Path path = dir.resolve("bls.skey");
    assertThrows(
        IOException.class,
        () ->
            key().writeTo(
                    path,
                    (channel, buf) -> {
                      channel.write(buf);
                      throw new IOException("disk full");
                    }));
    assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS), "partial key removed");
  }

  /** (+) The ordinary path still writes the key. */
  @Test
  void aNormalWriteCreatesTheKey(@TempDir Path dir) throws Exception {
    Path path = dir.resolve("bls.skey");
    key().writeTo(path);
    assertTrue(Files.size(path) > 0);
  }
}
