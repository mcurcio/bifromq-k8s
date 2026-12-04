package io.github.mcurcio.bifromq.kubernetesauth.core;

/** The result of {@link LoginValidator#validate}: a usable record, or why the object gives no rights. */
public sealed interface Validation permits Validation.Valid, Validation.Invalid {

  /** The spec meets every rule of the schema. */
  record Valid(LoginRecord record) implements Validation {}

  /** The spec breaks a rule of the schema; the object gives no rights. */
  record Invalid(String reason) implements Validation {}
}
