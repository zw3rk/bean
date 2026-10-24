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
package com.zw3rk.bean.testkit.cbordataset;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * How one (era, rule) of the dataset is run against bean: its explicit state (CBD rule 6), the
 * production decoder entry point it calls, and the throwable types that decoder declares as its
 * rejection.
 *
 * <p>One mapping per rule, created by a per-era factory, so the workstreams that map the remaining
 * rules of an era add entries to that era's own file and never touch another era's lines.
 */
public record RuleMapping(
    String rule,
    State state,
    String entryPoint,
    String reason,
    List<Class<? extends Throwable>> rejections,
    Codec codec) {

  /** The three states of a rule. */
  public enum State {
    /** Decode, re-encode and compare with the reference bytes. */
    ROUND_TRIP,
    /**
     * Decode only: bean has no encoder for this type (the reason says where its bytes come from).
     */
    DECODE_ONLY,
    /** Bean has no decoder entry point for this rule, or it is not mapped yet (the reason says). */
    UNMAPPED
  }

  /**
   * Decode {@code input}. A {@link State#ROUND_TRIP} codec returns bean's re-encoding of what it
   * decoded; a {@link State#DECODE_ONLY} codec returns {@code null}. It throws one of the declared
   * rejection types to reject, and must consume the whole input (trailing bytes are a rejection).
   */
  @FunctionalInterface
  public interface Codec {
    byte[] run(byte[] input) throws Throwable;
  }

  /** What a decoder must never be allowed to fold into REJECT: bugs and resource exhaustion. */
  private static final List<Class<? extends Throwable>> PROGRAMMING_ERRORS =
      List.of(
          NullPointerException.class,
          IndexOutOfBoundsException.class,
          ClassCastException.class,
          ArithmeticException.class,
          NegativeArraySizeException.class,
          StackOverflowError.class,
          OutOfMemoryError.class);

  private static final Pattern FILE_LINE = Pattern.compile(".*\\.java:\\d+.*");

  /** The reason may not be empty where it is required, and the entry point must cite file:line. */
  public RuleMapping {
    if (rule == null || rule.isBlank()) {
      throw new IllegalArgumentException("a rule mapping needs a rule name");
    }
    if (state == State.UNMAPPED) {
      require(reason, rule + ": UNMAPPED needs a stated reason");
      if (codec != null) {
        throw new IllegalArgumentException(rule + ": an UNMAPPED rule has no codec");
      }
    } else {
      require(entryPoint, rule + ": a mapped rule must cite its production entry point");
      if (!FILE_LINE.matcher(entryPoint).matches()) {
        throw new IllegalArgumentException(
            rule + ": the entry point must cite file:line, got: " + entryPoint);
      }
      if (codec == null || rejections == null || rejections.isEmpty()) {
        throw new IllegalArgumentException(
            rule + ": a mapped rule needs a codec and its declared rejection types");
      }
      for (Class<? extends Throwable> type : rejections) {
        for (Class<? extends Throwable> bug : PROGRAMMING_ERRORS) {
          if (type.isAssignableFrom(bug)) {
            throw new IllegalArgumentException(
                rule
                    + ": the rejection type "
                    + type.getName()
                    + " also covers "
                    + bug.getName()
                    + ", which is a CRASH and never a rejection (CBD rule 5); declare the"
                    + " decoder's own narrow types");
          }
        }
      }
      if (state == State.DECODE_ONLY) {
        require(reason, rule + ": DECODE_ONLY needs a stated reason");
      }
    }
    rejections = rejections == null ? List.of() : List.copyOf(rejections);
  }

  private static void require(String s, String message) {
    if (s == null || s.isBlank()) {
      throw new IllegalArgumentException(message);
    }
  }

  /** A rule whose decode and re-encode are compared with the reference. */
  @SafeVarargs
  public static RuleMapping roundTrip(
      String rule, String entryPoint, Codec codec, Class<? extends Throwable>... rejections) {
    return new RuleMapping(rule, State.ROUND_TRIP, entryPoint, null, List.of(rejections), codec);
  }

  /**
   * A rule whose decode and re-encode are compared with the reference, and whose mapping states how
   * the re-encoding is produced: {@code basis} names the production encoder and the upstream type
   * it follows. It is the mapping's {@code reason}; a ROUND_TRIP mapping needs none, and the NDC
   * report writes it as the rule's {@code reencoding_basis}.
   */
  @SafeVarargs
  public static RuleMapping roundTrip(
      String rule,
      String entryPoint,
      String basis,
      Codec codec,
      Class<? extends Throwable>... rejections) {
    require(basis, rule + ": a stated re-encoding basis may not be blank");
    return new RuleMapping(rule, State.ROUND_TRIP, entryPoint, basis, List.of(rejections), codec);
  }

  /** A rule bean can only decode; {@code reason} says why, and where its bytes come from. */
  @SafeVarargs
  public static RuleMapping decodeOnly(
      String rule,
      String entryPoint,
      String reason,
      Codec codec,
      Class<? extends Throwable>... rejections) {
    return new RuleMapping(rule, State.DECODE_ONLY, entryPoint, reason, List.of(rejections), codec);
  }

  /** A rule that is not run, with the reason a reviewer can check. */
  public static RuleMapping unmapped(String rule, String reason) {
    return new RuleMapping(rule, State.UNMAPPED, null, reason, List.of(), null);
  }

  /** Whether {@code thrown} is one of this decoder's declared rejection types. */
  public boolean isDeclaredRejection(Throwable thrown) {
    for (Class<? extends Throwable> type : rejections) {
      if (type.isInstance(thrown)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The rules whose encoding is itself hashed, from the dataset README (<em>Rules whose bytes are
   * hashed</em>). For these the re-encoding must equal the bytes exactly, with no normalisation.
   */
  public static final Set<String> HASHED_RULES =
      Set.of(
          "auxiliary_data",
          "native_script",
          "transaction_witness_set",
          "header",
          "redeemers",
          "plutus_data",
          "transaction_body");

  /** Whether this rule is compared byte for byte. */
  public boolean hashed() {
    return HASHED_RULES.contains(rule);
  }
}
