package io.github.mcurcio.bifromq.k8s.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * A login's {@code passwordHash}: {@code <algorithm>:<lowercase hex>}. The algorithm prefix leaves
 * room for stronger algorithms without a new field; today only {@code sha256:} (SHA-256 of the
 * UTF-8 password, 64 hex digits) is accepted.
 *
 * <p>It also gives the login's session stamp: a digest of the hash string, so it changes exactly when
 * the password does, and a session stamped with an older one is ended. The stamp is a digest so
 * that the hash string itself is not stored in a session's metadata; that is all it does. Like the
 * hash, it lets whoever reads it test guesses at a weak password.
 */
public final class PasswordHash {

  /** The one accepted form: {@code sha256:} and 64 lowercase hex digits. */
  public static final String PATTERN = "^sha256:[0-9a-f]{64}$";

  /** The length of the one accepted form. */
  public static final int LENGTH = "sha256:".length() + 64;

  private static final Pattern FORM = Pattern.compile(PATTERN);
  private static final HexFormat HEX = HexFormat.of();
  private static final String DIGEST = "SHA-256";
  /** Separates the stamp's input from any other use of a digest of the same string. */
  private static final String STAMP_CONTEXT = "bifromq-k8s session stamp\n";

  private final String value;
  private final byte[] digest;
  private final String sessionStamp;

  private PasswordHash(String value) {
    this.value = value;
    this.digest = HEX.parseHex(value.substring(value.indexOf(':') + 1));
    this.sessionStamp = HEX.formatHex(sha256((STAMP_CONTEXT + value).getBytes(StandardCharsets.UTF_8)));
  }

  /** Parses {@code value}; throws IllegalArgumentException unless it matches {@link #PATTERN}. */
  public static PasswordHash parse(String value) {
    if (value == null || !FORM.matcher(value).matches()) {
      throw new IllegalArgumentException("not a password hash of the form " + PATTERN);
    }
    return new PasswordHash(value);
  }

  /** The hash as written in the object. */
  public String value() {
    return value;
  }

  /** True when {@code password} (as sent, UTF-8) hashes to this value; constant time. */
  public boolean matches(byte[] password) {
    return MessageDigest.isEqual(sha256(password), digest);
  }

  /** 64 lowercase hex digits that change exactly when the hash (so the password) changes. */
  public String sessionStamp() {
    return sessionStamp;
  }

  private static byte[] sha256(byte[] input) {
    try {
      return MessageDigest.getInstance(DIGEST).digest(input);
    } catch (NoSuchAlgorithmException e) {
      // Every Java runtime must provide SHA-256.
      throw new IllegalStateException(e);
    }
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PasswordHash p && p.value.equals(value);
  }

  @Override
  public int hashCode() {
    return value.hashCode();
  }

  /** Never the hash itself, so a record printed in a log does not leak it. */
  @Override
  public String toString() {
    return "PasswordHash[sha256]";
  }
}
