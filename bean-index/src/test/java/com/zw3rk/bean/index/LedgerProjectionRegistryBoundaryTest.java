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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Guards the owner-neutral pool/delegation/DRep state boundary of {@link LedgerProjection}. */
final class LedgerProjectionRegistryBoundaryTest {

  @Test
  void snapshotRegistryComponentsExposeOnlyOwnerNeutralValueTypes() {
    Map<String, String> components =
        Arrays.stream(LedgerProjection.Snapshot.class.getRecordComponents())
            .collect(
                java.util.stream.Collectors.toMap(
                    RecordComponent::getName,
                    component -> component.getGenericType().getTypeName()));

    assertEquals(
        "java.util.Map<java.lang.String, "
            + "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection$Anchor>",
        components.get("poolMetadata"));
    assertEquals(
        "java.util.Map<"
            + "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection$Credential, "
            + "byte[]>",
        components.get("delegations"));
    assertEquals(
        "java.util.Set<"
            + "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection$Credential>",
        components.get("dreps"));
    assertEquals(
        "java.util.Map<"
            + "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection$Credential, "
            + "com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection$Anchor>",
        components.get("drepAnchors"));
  }

  @Test
  void publicRegistryMethodsDoNotAcceptOrReturnRawLedgerCredentials() {
    List<String> registryMethods =
        Arrays.stream(LedgerProjection.class.getMethods())
            .filter(
                method ->
                    Set.of(
                            "poolMetadata",
                            "poolAnchors",
                            "delegationOf",
                            "delegations",
                            "isRegisteredDRep",
                            "dreps",
                            "drepAnchors")
                        .contains(method.getName()))
            .map(method -> method.toGenericString())
            .toList();

    assertFalse(
        registryMethods.stream()
            .anyMatch(
                signature ->
                    signature.contains("com.zw3rk.bean.ledger.conway.Credential")
                        || signature.contains("com.zw3rk.bean.ledger.conway.Cert")),
        registryMethods.toString());
  }

  @Test
  void snapshotOrdersCredentialsByScriptFlagThenUnsignedHash() {
    Credential keyHigh = new Credential(false, filled(28, 0xFF));
    Credential keyLow = new Credential(false, filled(28, 0x01));
    Credential scriptLow = new Credential(true, filled(28, 0x00));
    Credential scriptHigh = new Credential(true, filled(28, 0x80));
    byte[] pool = filled(28, 0x33);
    Anchor anchor = new Anchor("https://drep.example/meta.json", filled(32, 0x44));
    LedgerProjection.Snapshot snapshot =
        new LedgerProjection.Snapshot(
            Fixtures.point(42, 0x55),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(keyHigh, pool, scriptHigh, pool, keyLow, pool, scriptLow, pool),
            Set.of(scriptHigh, keyHigh, scriptLow, keyLow),
            Map.of(keyHigh, anchor, scriptHigh, anchor, keyLow, anchor, scriptLow, anchor),
            Map.of(),
            Map.of(),
            Map.of(),
            GovState.EMPTY);

    List<Credential> expected = List.of(keyLow, keyHigh, scriptLow, scriptHigh);
    assertEquals(expected, snapshot.delegations().keySet().stream().toList());
    assertEquals(expected, snapshot.dreps().stream().toList());
    assertEquals(expected, snapshot.drepAnchors().keySet().stream().toList());

    snapshot.delegations().get(keyLow)[0] ^= 0x7F;
    assertArrayEquals(pool, snapshot.delegations().get(keyLow));
  }

  @Test
  void eventCredentialsRemainDefensivelyCopiedThroughProjectionState() {
    Credential drep = new Credential(false, filled(28, 0x11));
    Anchor anchor = new Anchor("https://drep.example/meta.json", filled(32, 0x22));
    LedgerProjection projection = new LedgerProjection();
    projection.restore(
        new LedgerProjection.Snapshot(
            Fixtures.point(42, 0x33),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Set.of(drep),
            Map.of(drep, anchor),
            Map.of(),
            Map.of(),
            Map.of(),
            GovState.EMPTY));

    projection.dreps().iterator().next().hash()[0] ^= 0x7F;
    projection.drepAnchors().get(drep).hash()[0] ^= 0x7F;

    assertEquals(drep, projection.dreps().iterator().next());
    assertArrayEquals(anchor.hash(), projection.drepAnchors().get(drep).hash());
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
