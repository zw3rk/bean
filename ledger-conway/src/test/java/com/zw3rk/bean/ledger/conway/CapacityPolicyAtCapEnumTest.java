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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Owner Decision 5B — the consolidated {@link CapacityPolicy.AtCapPolicy} switch ({@code
 * -Dcardano.bean.mempool.atCapPolicy}).
 *
 * <p>Covers the default (unset {@code atCapPolicy} and unset legacy flags {@code SHED}s the
 * chain: I6 + I8 armed, I9 probe budget 256), each explicit posture, the fail-fast malformed
 * value, and backward compatibility with the explicit legacy flags.
 */
final class CapacityPolicyAtCapEnumTest {

  @AfterEach
  void clearAtCapProperties() {
    System.clearProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY);
    System.clearProperty(CapacityPolicy.AT_CAP_SHED_OLDEST_PROPERTY);
    System.clearProperty(CapacityPolicy.AT_CAP_SHED_LEAF_FALLBACK_PROPERTY);
    System.clearProperty(CapacityPolicy.AT_CAP_REJECT_PROPERTY);
    System.clearProperty(CapacityPolicy.SHED_ROOT_PROBE_BUDGET_PROPERTY);
    System.clearProperty("cardano.bean.mempool.localShedReserve");
  }

  @Test
  @DisplayName("(-) unset policy and unset legacy flags default to SHED (I6+I8+probe 256)")
  void unsetDefaultsToShed() {
    assertEquals(CapacityPolicy.AtCapPolicy.SHED, CapacityPolicy.resolveAtCapPolicy());

    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertTrue(chain.atCapShed().armed(), "I6 armed by default");
    assertTrue(chain.atCapShed().leafFallbackArmed(), "I8 armed by default");
    assertEquals(256, chain.atCapShed().rootProbeBudget(), "I9 bounded by default");
    assertFalse(chain.atCapReject().armed(), "I5 disarmed by default");
    assertEquals(
        CapacityPolicy.Decision.SHED_INCREMENTAL,
        chain.decide(pool(10, 10, 0), CapacityPolicy.Path.FULL),
        "the pure count-cap case sheds incrementally by default");
  }

  @Test
  @DisplayName("(+) atCapPolicy=reject arms the O(1) hard-reject and disarms the shed")
  void rejectPolicyArmsReject() {
    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "reject");

    assertEquals(CapacityPolicy.AtCapPolicy.REJECT, CapacityPolicy.resolveAtCapPolicy());

    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertFalse(chain.atCapShed().armed(), "I6 disarmed under REJECT");
    assertTrue(chain.atCapReject().armed(), "I5 armed under REJECT");
    assertEquals(
        CapacityPolicy.Decision.REJECT,
        chain.decide(pool(10, 10, 0), CapacityPolicy.Path.FULL),
        "the pure count-cap case hard-rejects under REJECT");
  }

  @Test
  @DisplayName("(+) atCapPolicy=legacy restores the O(pool) eviction path")
  void legacyPolicyDisarmsBoth() {
    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "legacy");

    assertEquals(CapacityPolicy.AtCapPolicy.LEGACY, CapacityPolicy.resolveAtCapPolicy());

    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertFalse(chain.atCapShed().armed(), "I6 disarmed under LEGACY");
    assertFalse(chain.atCapReject().armed(), "I5 disarmed under LEGACY");
    assertEquals(
        CapacityPolicy.Decision.EVICT_LEGACY,
        chain.decide(pool(10, 10, 0), CapacityPolicy.Path.FULL),
        "a pool with a sheddable victim takes the legacy eviction path under LEGACY");
  }

  @Test
  @DisplayName("(+) the policy value is case-insensitive and ignores surrounding whitespace")
  void policyValueIsCaseInsensitive() {
    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "  ShEd  ");
    assertEquals(CapacityPolicy.AtCapPolicy.SHED, CapacityPolicy.resolveAtCapPolicy());
    assertTrue(CapacityPolicy.chain().atCapShed().armed());

    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "ReJeCt");
    assertEquals(CapacityPolicy.AtCapPolicy.REJECT, CapacityPolicy.resolveAtCapPolicy());
  }

  @Test
  @DisplayName("(-) malformed atCapPolicy fails fast with IllegalArgumentException")
  void malformedPolicyThrows() {
    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "bogus");

    assertThrows(
        IllegalArgumentException.class,
        CapacityPolicy::resolveAtCapPolicy,
        "a malformed explicit policy must fail fast, not misconfigure the producer");
    assertThrows(
        IllegalArgumentException.class,
        CapacityPolicy::chain,
        "chain construction must fail fast on a malformed explicit policy");
  }

  @Test
  @DisplayName("(regression) explicit atCapShedOldest=false still disarms to LEGACY")
  void legacyExplicitShedFalseHonored() {
    System.setProperty(CapacityPolicy.AT_CAP_SHED_OLDEST_PROPERTY, "false");

    assertEquals(CapacityPolicy.AtCapPolicy.LEGACY, CapacityPolicy.resolveAtCapPolicy());

    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertFalse(chain.atCapShed().armed());
    assertFalse(chain.atCapReject().armed());
  }

  @Test
  @DisplayName("(regression) explicit atCapReject=true with shed unset still arms REJECT")
  void legacyExplicitRejectTrueHonored() {
    System.setProperty(CapacityPolicy.AT_CAP_REJECT_PROPERTY, "true");

    assertEquals(CapacityPolicy.AtCapPolicy.REJECT, CapacityPolicy.resolveAtCapPolicy());

    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertFalse(chain.atCapShed().armed());
    assertTrue(chain.atCapReject().armed());
    assertEquals(
        CapacityPolicy.Decision.REJECT,
        chain.decide(pool(10, 10, 0), CapacityPolicy.Path.FULL));
  }

  @Test
  @DisplayName("(regression) explicit atCapShedOldest=true still arms the shed")
  void legacyExplicitShedTrueHonored() {
    System.setProperty(CapacityPolicy.AT_CAP_SHED_OLDEST_PROPERTY, "true");

    assertEquals(CapacityPolicy.AtCapPolicy.SHED, CapacityPolicy.resolveAtCapPolicy());
    assertTrue(CapacityPolicy.chain().atCapShed().armed());
  }

  @Test
  @DisplayName("(+) an explicit legacy flag overrides the set base posture")
  void explicitLegacyFlagOverridesSetBase() {
    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "shed");
    System.setProperty(CapacityPolicy.AT_CAP_SHED_OLDEST_PROPERTY, "false");

    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertFalse(
        chain.atCapShed().armed(), "the explicit legacy flag wins over the SHED base posture");
  }

  @Test
  @DisplayName("(+) an explicit legacy flag arms its knob on top of a LEGACY base")
  void explicitLegacyFlagArmsOverLegacyBase() {
    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "legacy");
    System.setProperty(CapacityPolicy.AT_CAP_SHED_OLDEST_PROPERTY, "true");

    assertTrue(
        CapacityPolicy.chain().atCapShed().armed(),
        "the explicit legacy flag wins over the LEGACY base posture");
  }

  @Test
  @DisplayName("(+) SHED honors an explicitly set root-probe budget instead of 256")
  void shedHonorsExplicitProbeBudget() {
    System.setProperty(CapacityPolicy.AT_CAP_POLICY_PROPERTY, "shed");
    System.setProperty(CapacityPolicy.SHED_ROOT_PROBE_BUDGET_PROPERTY, "512");

    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertTrue(chain.atCapShed().armed());
    assertTrue(chain.atCapShed().leafFallbackArmed());
    assertEquals(512, chain.atCapShed().rootProbeBudget(), "the explicit budget wins over 256");
  }

  @Test
  @DisplayName("(regression) the local-shed reserve stays orthogonal to the SHED default")
  void localShedReserveStaysOrthogonal() {
    System.setProperty("cardano.bean.mempool.localShedReserve", "5");

    assertEquals(
        CapacityPolicy.AtCapPolicy.SHED,
        CapacityPolicy.resolveAtCapPolicy(),
        "the I1 reserve must not opt out of the SHED default");
    CapacityPolicy.Chain chain = CapacityPolicy.chain();
    assertTrue(chain.atCapShed().armed());
    assertEquals(5, chain.shedOrder().reserve());
  }

  /** A held set at the tx-count cap with no local transactions (everything sheddable). */
  private static CapacityPolicy.Pool pool(long maxTxCount, int heldCount, int localHeldCount) {
    return new CapacityPolicy.Pool() {
      @Override
      public long maxTxCount() {
        return maxTxCount;
      }

      @Override
      public int heldCount() {
        return heldCount;
      }

      @Override
      public int localHeldCount() {
        return localHeldCount;
      }

      @Override
      public boolean localOrigin(String idHex) {
        return false;
      }

      @Override
      public boolean diffused(String idHex) {
        return false;
      }
    };
  }
}
