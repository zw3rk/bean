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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * A phase-1 ledger rule was violated while applying a transaction.
 *
 * <p>The {@code message} is the human-readable reason (logging, the mempool's text reason). When
 * the failure maps to a modelled Conway {@link ConwayApplyTxErr}, the exception also carries that
 * structured form so the LocalTxSubmission server can emit a real {@code HardForkApplyTxErr} reject
 * (rather than a text string that breaks cardano-cli — #42(B)). Most rules don't yet have a
 * structured form; for those {@link #structuredError()} is empty and the text reason is used.
 */
public final class ValidationException extends RuntimeException {

  // The structured ledger error, when one is modelled. Not part of equals/serialisation — it is a
  // value object reconstructable from the failure, carried alongside the message for the N2C reply.
  private final transient ConwayApplyTxErr structured;
  private final transient WitnessSet.PlutusScript.Language scriptLanguage;
  private final transient ScriptContextBuilder.ContextError contextError;
  // NDC-11: further structured failures of the same transaction, collected by read-only
  // continuation checks after the first refusal. Never consulted for the verdict, the message,
  // or the wire reply — only for multi-predicate matching.
  private final transient List<ConwayApplyTxErr> additionalStructuredErrors;

  public ValidationException(String message) {
    this(message, null, null, null);
  }

  public ValidationException(String message, ConwayApplyTxErr structured) {
    this(message, structured, null, null);
  }

  public ValidationException(
      String message,
      WitnessSet.PlutusScript.Language scriptLanguage,
      ScriptContextBuilder.ContextError contextError) {
    this(message, null, scriptLanguage, contextError);
  }

  public ValidationException(
      String message,
      ConwayApplyTxErr structured,
      WitnessSet.PlutusScript.Language scriptLanguage,
      ScriptContextBuilder.ContextError contextError) {
    this(message, structured, scriptLanguage, contextError, List.of());
  }

  private ValidationException(
      String message,
      ConwayApplyTxErr structured,
      WitnessSet.PlutusScript.Language scriptLanguage,
      ScriptContextBuilder.ContextError contextError,
      List<ConwayApplyTxErr> additionalStructuredErrors) {
    super(message);
    this.structured = structured;
    this.scriptLanguage = scriptLanguage;
    this.contextError = contextError;
    this.additionalStructuredErrors = List.copyOf(additionalStructuredErrors);
  }

  /** The structured Conway {@code ApplyTxErr}, when this failure has a modelled form. */
  public Optional<ConwayApplyTxErr> structuredError() {
    return Optional.ofNullable(structured);
  }

  /**
   * NDC-11: the further structured failures collected after this refusal, in collection order.
   * Never consulted for the verdict, the message, or the wire reply.
   */
  public List<ConwayApplyTxErr> additionalStructuredErrors() {
    return additionalStructuredErrors;
  }

  /**
   * NDC-11: every structured failure of this rejection — the primary {@link #structuredError()}
   * first (when modelled), then {@link #additionalStructuredErrors()} in order, preserving the
   * multiplicity of distinct errors while never duplicating the exact primary instance.
   */
  public List<ConwayApplyTxErr> allStructuredErrors() {
    if (structured == null) {
      return additionalStructuredErrors;
    }
    List<ConwayApplyTxErr> all = new ArrayList<>(additionalStructuredErrors.size() + 1);
    all.add(structured);
    for (ConwayApplyTxErr extra : additionalStructuredErrors) {
      if (extra != null && extra != structured) {
        all.add(extra);
      }
    }
    return Collections.unmodifiableList(all);
  }

  /**
   * NDC-11: a copy of this failure collecting {@code extras} alongside it. The message, the primary
   * structured error, the script language and the context error are unchanged, so every consumer
   * that reads only those (logging, {@code BlockValidator} suppression, the N2C wire reply) sees
   * exactly the primary refusal.
   */
  public ValidationException withAdditionalStructuredErrors(Collection<ConwayApplyTxErr> extras) {
    List<ConwayApplyTxErr> combined = new ArrayList<>(additionalStructuredErrors);
    if (extras != null) {
      for (ConwayApplyTxErr extra : extras) {
        if (extra != null) {
          combined.add(extra);
        }
      }
    }
    return new ValidationException(
        getMessage(), structured, scriptLanguage, contextError, combined);
  }

  /**
   * The failing Plutus script's language when this exception was raised by {@link Phase2Validator}
   * script collection ({@code CollectErrors}), or empty when not language-specific.
   */
  public Optional<WitnessSet.PlutusScript.Language> scriptLanguage() {
    return Optional.ofNullable(scriptLanguage);
  }

  /**
   * The typed {@link ScriptContextBuilder.ContextError} when this exception was raised by {@link
   * Phase2Validator} script-context translation ({@code CollectErrors [BadTranslation …]}).
   */
  public Optional<ScriptContextBuilder.ContextError> contextError() {
    return Optional.ofNullable(contextError);
  }
}
