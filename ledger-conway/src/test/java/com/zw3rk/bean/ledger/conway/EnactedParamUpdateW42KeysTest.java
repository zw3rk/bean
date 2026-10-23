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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A stored re-read of update key 49 uses {@link PParamUpdateGrammar.Rules#STORED} until a W42 arm,
 * and {@link PParamUpdateGrammar.Rules#STORED_W41} after it. Arming W42 does not need {@link
 * LeiosPrototype#ALLOW_INCOMPLETE_W42}. Arming W36 leaves the key set alone.
 */
final class EnactedParamUpdateW42KeysTest {

  private static final byte[] KEY_49 = HexFormat.of().parseHex("a1183100");

  @BeforeEach
  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  /** (+) Arming W42 with the property unset widens the stored key set and reads key 49 back. */
  @Test
  void armingW42WithoutTheOptInReadsKey49Back() {
    assertFalse(LeiosPrototype.incompleteW42Allowed());
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertTrue(PParamUpdateGrammar.widerUpdateKeys());
    assertDoesNotThrow(() -> EnactedParamUpdate.decode(KEY_49));
  }

  @Test
  void aSuccessfulW42ArmReadsKey49Back() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertTrue(PParamUpdateGrammar.widerUpdateKeys());
    assertDoesNotThrow(() -> EnactedParamUpdate.decode(KEY_49));
  }

  @Test
  void armingW36KeepsTheStoredKeySet() {
    LeiosPrototype.arm(LeiosPrototype.W36);
    assertFalse(PParamUpdateGrammar.widerUpdateKeys());
    assertThrows(TxPartGrammar.Refused.class, () -> EnactedParamUpdate.decode(KEY_49));
  }
}
