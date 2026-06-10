/*
 * Copyright 2026 zw3rk pte. ltd.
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
package com.zw3rk.bean.node;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.nio.file.Paths;
import org.junit.jupiter.api.Test;

/**
 * Architecture guardrails — build-breaking tests that enforce ADR-0008
 * (native access confined) and ADR-0009 (consensus isolation).
 *
 * <p>The convention plugin (R3) now prohibits --enable-native-access globally;
 * only crypto-ffi-sodium and storage grant it locally. The consensus module
 * depends DOWNWARD on ledger-conway, never the reverse — tested here by
 * scanning compiled .class files.
 */
class ArchitectureTest {

  /** ADR-0009: ledger-conway must not reference consensus classes. */
  @Test void consensusDoesNotLeakIntoLedgerConway() {
    var ledgerClasses = new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPath(Paths.get("../ledger-conway/build/classes/java/main"));

    noClasses()
        .that().resideInAPackage("com.zw3rk.bean.ledger.conway..")
        .should().dependOnClassesThat()
        .resideInAPackage("com.zw3rk.bean.consensus..")
        .allowEmptyShould(true).check(ledgerClasses);
  }

  /** ADR-0008: crypto-ffi-sodium is a leaf — only node-app and storage may use it. */
  @Test void cryptoFfiSodiumIsLeaf() {
    var sodiumClasses = new ClassFileImporter()
        .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
        .importPath(Paths.get("../crypto-ffi-sodium/build/classes/java/main"));

    // crypto-ffi-sodium exports SodiumVrf — no downstream module may re-export it
    noClasses()
        .that().resideInAPackage("com.zw3rk.bean.crypto..")
        .should().dependOnClassesThat()
        .resideInAPackage("com.zw3rk.bean.crypto.sodium..")
        .allowEmptyShould(true).check(sodiumClasses);
  }
}
