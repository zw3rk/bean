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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.CollectError;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2.CollectFailure;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * PLT10-2: once a script in a level fails collection, later scripts in the same level that still
 * need their arguments applied are skipped — while a later script with no redeemer still records
 * its {@code NoRedeemer}, and other levels are unaffected.
 *
 * <p>The rule, cardano-ledger {@code Alonzo/Plutus/Evaluate.hs:175-182}: {@code gg (Right _) (Left
 * cs) = Left cs} skips {@code apply} ({@code NoCostModel} and {@code BadTranslation}) for
 * subsequent scripts with redeemers once the level accumulator has failed, while {@code gg (Left a)
 * (Left cs)} still conses a later {@code NoRedeemer}.
 *
 * <p>bean applied every script in the level whatever failed before it, so one level reported a
 * {@code BadTranslation} the reference never computes.
 */
final class Regression_plt10_2_collect_level_short_circuits_apply {

  private static final WitnessSet.Redeemer.Tag SPEND = WitnessSet.Redeemer.Tag.SPEND;

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) After a {@code NO_REDEEMER}, a later script's arguments are not applied. */
  @Test
  void afterANoRedeemerLaterArgumentsAreNotApplied() {
    Fixture f = new Fixture();
    // script 0 has no redeemer; script 1 has one but would fail translation; script 2 has none.
    List<Object> used =
        List.of(
            f.used(0, WitnessSet.PlutusScript.Language.V1),
            f.used(1, WitnessSet.PlutusScript.Language.V1),
            f.used(2, WitnessSet.PlutusScript.Language.V1));
    WitnessSet witnesses = f.witnesses(f.redeemer(1));
    List<CollectError> errors = new ArrayList<>();
    List<Object> collected = new ArrayList<>();
    f.collect(used, witnesses, f.pparamsWithV1(), errors, collected);

    assertEquals(List.of(), f.argumentCalls, "script 1 is skipped, never applied");
    assertEquals(
        List.of(CollectFailure.NO_REDEEMER, CollectFailure.NO_REDEEMER),
        errors.stream().map(CollectError::failure).toList(),
        "only the two missing redeemers are reported, no translation of script 1");
    assertEquals(List.of(0, 2), errors.stream().map(CollectError::index).toList());
    assertEquals(List.of(), collected);
  }

  /** (−) After a {@code NO_COST_MODEL}, a later script's arguments are not applied either. */
  @Test
  void afterANoCostModelLaterArgumentsAreNotApplied() {
    Fixture f = new Fixture();
    // script 0 is V2 (no deployed cost model); script 1 is V1 (modelled) but untranslatable.
    List<Object> used =
        List.of(
            f.used(0, WitnessSet.PlutusScript.Language.V2),
            f.used(1, WitnessSet.PlutusScript.Language.V1));
    WitnessSet witnesses = f.witnesses(f.redeemer(0), f.redeemer(1));
    List<CollectError> errors = new ArrayList<>();
    List<Object> collected = new ArrayList<>();
    f.collect(used, witnesses, f.pparamsWithV1(), errors, collected);

    assertEquals(List.of(), f.argumentCalls, "script 1 is skipped, never applied");
    assertEquals(
        List.of(CollectFailure.NO_COST_MODEL),
        errors.stream().map(CollectError::failure).toList(),
        "no translation of script 1 is reported");
    assertEquals(List.of(), collected);
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /** (+) A failure in one level never skips another: each level collects on its own. */
  @Test
  void aFailureInOneLevelDoesNotSkipAnother() {
    Fixture fail = new Fixture();
    List<CollectError> failedErrors = new ArrayList<>();
    fail.collect(
        List.of(fail.used(0, WitnessSet.PlutusScript.Language.V1)),
        fail.witnesses(),
        fail.pparamsWithV1(),
        failedErrors,
        new ArrayList<>());
    assertEquals(1, failedErrors.size(), "the first level fails with NO_REDEEMER");

    Fixture next = new Fixture();
    List<CollectError> errors = new ArrayList<>();
    List<Object> collected = new ArrayList<>();
    next.collect(
        List.of(next.used(0, WitnessSet.PlutusScript.Language.V1)),
        next.witnesses(next.redeemer(0)),
        next.pparamsWithV1(),
        errors,
        collected);
    assertEquals(List.of(), errors, "the next level still collects");
    assertEquals(1, collected.size(), "its script is applied");
    assertEquals(List.of(0), next.argumentCalls, "its arguments were built");
  }

  /** (+) Successes still accumulate beside a later missing redeemer in the same level. */
  @Test
  void successesAccumulateBesideALaterMissingRedeemer() {
    Fixture f = new Fixture();
    List<Object> used =
        List.of(
            f.used(0, WitnessSet.PlutusScript.Language.V1),
            f.used(1, WitnessSet.PlutusScript.Language.V1));
    WitnessSet witnesses = f.witnesses(f.redeemer(0));
    List<CollectError> errors = new ArrayList<>();
    List<Object> collected = new ArrayList<>();
    f.collect(used, witnesses, f.pparamsWithV1(), errors, collected);

    assertEquals(1, collected.size(), "script 0 is collected");
    assertEquals(
        List.of(CollectFailure.NO_REDEEMER),
        errors.stream().map(CollectError::failure).toList(),
        "script 1 still records its missing redeemer");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** Reflection over the private {@code collectLevel}: {@code Used} and {@code LevelArgs}. */
  private static final class Fixture {
    final List<Integer> argumentCalls = new ArrayList<>();
    final Constructor<?> usedCtor;
    final Method collectLevel;
    final Class<?> levelArgsClass;

    Fixture() {
      try {
        Class<?> usedClass =
            Class.forName("com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2$Used");
        usedCtor = usedClass.getDeclaredConstructors()[0];
        usedCtor.setAccessible(true);
        levelArgsClass =
            Class.forName("com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2$LevelArgs");
        collectLevel =
            DijkstraPhase2.class.getDeclaredMethod(
                "collectLevel",
                List.class,
                WitnessSet.class,
                levelArgsClass,
                ProtocolParams.class,
                List.class,
                List.class);
        collectLevel.setAccessible(true);
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    }

    Object used(int index, WitnessSet.PlutusScript.Language language) {
      try {
        return usedCtor.newInstance(
            SPEND,
            index,
            filled(28, 0xA0 + index),
            new WitnessSet.PlutusScript(language, new byte[] {0x01}));
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    }

    WitnessSet.Redeemer redeemer(int index) {
      return new WitnessSet.Redeemer(SPEND, index, null, new byte[] {(byte) 0xd8, 0x47}, 0, 0);
    }

    WitnessSet witnesses(WitnessSet.Redeemer... redeemers) {
      return new WitnessSet(
          List.of(),
          List.of(),
          false,
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          List.of(),
          List.of(redeemers));
    }

    ProtocolParams pparamsWithV1() {
      return new ProtocolParams(
          0,
          0,
          0,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          0,
          0,
          0,
          new CostModels(Map.of(CostModels.PLUTUS_V1, new long[0])));
    }

    /** A {@code LevelArgs} whose translation throws for script 1 and succeeds otherwise. */
    Object levelArgs() {
      InvocationHandler handler =
          (proxy, method, args) -> {
            if (method.getName().equals("arguments")) {
              WitnessSet.Redeemer redeemer = (WitnessSet.Redeemer) args[1];
              argumentCalls.add(redeemer.index());
              if (redeemer.index() == 1) {
                throw new IllegalStateException("boom");
              }
              return List.of();
            }
            if (method.getName().equals("encodeV4") || method.getName().equals("encodeConway")) {
              return Optional.empty();
            }
            if (method.getName().equals("encodeLegacy")) {
              return new byte[0];
            }
            throw new AssertionError("unexpected " + method);
          };
      return Proxy.newProxyInstance(
          getClass().getClassLoader(), new Class<?>[] {levelArgsClass}, handler);
    }

    @SuppressWarnings("unchecked")
    void collect(
        List<Object> used,
        WitnessSet witnesses,
        ProtocolParams pparams,
        List<CollectError> errors,
        List<Object> collected) {
      try {
        collectLevel.invoke(
            null, used, witnesses, levelArgs(), pparams, errors, (List<Object>) collected);
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    }

    private static byte[] filled(int n, int b) {
      byte[] a = new byte[n];
      Arrays.fill(a, (byte) b);
      return a;
    }
  }
}
