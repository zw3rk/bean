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
    super(message);
    this.structured = structured;
    this.scriptLanguage = scriptLanguage;
    this.contextError = contextError;
  }

  /** The structured Conway {@code ApplyTxErr}, when this failure has a modelled form. */
  public Optional<ConwayApplyTxErr> structuredError() {
    return Optional.ofNullable(structured);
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
