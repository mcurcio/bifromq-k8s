package io.github.mcurcio.bifromq.k8s.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The plugin's one table of logins, filled from MqttLogin objects by a list then watch. Checks read
 * it through {@link #lookup}, which reads an immutable snapshot published through a volatile field:
 * O(1), lock-free, never blocking a connection's event loop. Writers (the watch thread) serialise on
 * a lock and publish a new snapshot after each change.
 *
 * <ul>
 *   <li>Before the first full read the table is {@link State#NOT_READ} and empty.
 *   <li>An invalid object, and every object of a set claiming one client id, gives no rights.
 *   <li>A lost watch makes the table {@link State#STALE}; a stale table is kept, never emptied.
 *   <li>A deleted object (or one gone from a full read) leaves the table at once: fails closed.
 * </ul>
 */
public final class LoginTable {

  /** Where the table stands against the cluster. */
  public enum State {
    /** No full read yet: the table is empty and the plugin refuses every login. */
    NOT_READ,
    /** A full read, then a live watch: the table follows the cluster. */
    CONFIRMED,
    /** The watch was lost or a re-read failed: the last table is kept unchanged. */
    STALE
  }

  private final Clock clock;
  private final Object lock = new Object();

  // Guarded by lock.
  private final Map<String, Validation> objects = new HashMap<>();

  private volatile Snapshot snapshot = Snapshot.EMPTY;

  public LoginTable(Clock clock) {
    this.clock = clock;
  }

  /** A full read: every object in the namespace, keyed by namespace/name. */
  public void replaceAll(Map<String, Map<String, Object>> specsByKey, Instant at) {
    synchronized (lock) {
      objects.clear();
      specsByKey.forEach((key, spec) -> objects.put(key, LoginValidator.validate(spec)));
      publish(State.CONFIRMED, at);
    }
  }

  /** A watch event: the object was added or changed. Ignored before the first full read. */
  public void upsert(String objectKey, Map<String, Object> spec) {
    synchronized (lock) {
      if (snapshot.state == State.NOT_READ) {
        return;
      }
      objects.put(objectKey, LoginValidator.validate(spec));
      publish(snapshot.state, snapshot.lastConfirmed);
    }
  }

  /** A watch event: the object was deleted, so its login is gone. Ignored before the first full read. */
  public void remove(String objectKey) {
    synchronized (lock) {
      if (snapshot.state == State.NOT_READ || objects.remove(objectKey) == null) {
        return;
      }
      publish(snapshot.state, snapshot.lastConfirmed);
    }
  }

  /** The watch proved itself current (a bookmark). Ignored before the first full read. */
  public void confirm(Instant at) {
    synchronized (lock) {
      if (snapshot.state == State.NOT_READ) {
        return;
      }
      snapshot = snapshot.withState(State.CONFIRMED, at);
    }
  }

  /** The watch was lost or a re-read failed: keep everything, stop calling it confirmed. */
  public void markStale() {
    synchronized (lock) {
      if (snapshot.state == State.CONFIRMED) {
        snapshot = snapshot.withState(State.STALE, snapshot.lastConfirmed);
      }
    }
  }

  /** The login for {@code clientId}, or empty (never read, unknown, invalid or conflicting). */
  public Optional<LoginRecord> lookup(String clientId) {
    return Optional.ofNullable(snapshot.logins.get(clientId));
  }

  public State state() {
    return snapshot.state;
  }

  public boolean firstReadDone() {
    return snapshot.state != State.NOT_READ;
  }

  /** How many logins the table holds. */
  public int size() {
    return snapshot.logins.size();
  }

  /** Keys (namespace/name) of the objects that break the schema. */
  public Set<String> invalidObjects() {
    return snapshot.invalid;
  }

  /** Keys (namespace/name) of the objects that claim a client id another valid object claims. */
  public Set<String> conflictingObjects() {
    return snapshot.conflicting;
  }

  /**
   * Why each object that gives no rights gives none, by key (namespace/name): its broken rule, or the
   * objects that claim the same client id. Never a password hash.
   */
  public Map<String, String> problems() {
    return snapshot.problems;
  }

  /** True when an object with this key (namespace/name) is in the table, whatever it gives. */
  public boolean holds(String objectKey) {
    synchronized (lock) {
      return objects.containsKey(objectKey);
    }
  }

  /** When a full read or a bookmark last confirmed the table. */
  public Optional<Instant> lastConfirmed() {
    return Optional.ofNullable(snapshot.lastConfirmed);
  }

  /** How long since the table was last confirmed, by the injected clock. */
  public Optional<Duration> age() {
    Instant last = snapshot.lastConfirmed;
    return last == null ? Optional.empty() : Optional.of(Duration.between(last, clock.instant()));
  }

  // Called with lock held.
  private void publish(State state, Instant lastConfirmed) {
    Map<String, List<String>> keysByClient = new HashMap<>();
    Map<String, LoginRecord> recordByClient = new HashMap<>();
    Set<String> invalid = new TreeSet<>();
    Map<String, String> problems = new TreeMap<>();
    objects.forEach(
        (key, validation) -> {
          if (validation instanceof Validation.Valid valid) {
            String clientId = valid.record().clientId();
            keysByClient.computeIfAbsent(clientId, c -> new ArrayList<>()).add(key);
            recordByClient.put(clientId, valid.record());
          } else if (validation instanceof Validation.Invalid broken) {
            invalid.add(key);
            problems.put(key, broken.reason());
          }
        });
    Map<String, LoginRecord> logins = new HashMap<>();
    Set<String> conflicting = new TreeSet<>();
    keysByClient.forEach(
        (clientId, keys) -> {
          if (keys.size() == 1) {
            logins.put(clientId, recordByClient.get(clientId));
          } else {
            conflicting.addAll(keys);
            for (String key : keys) {
              problems.put(
                  key,
                  "its clientId is also claimed by "
                      + keys.stream().filter(k -> !k.equals(key)).sorted().collect(Collectors.joining(", ")));
            }
          }
        });
    snapshot =
        new Snapshot(
            Collections.unmodifiableMap(logins),
            state,
            lastConfirmed,
            Collections.unmodifiableSet(invalid),
            Collections.unmodifiableSet(conflicting),
            Collections.unmodifiableMap(problems));
  }

  private record Snapshot(
      Map<String, LoginRecord> logins,
      State state,
      Instant lastConfirmed,
      Set<String> invalid,
      Set<String> conflicting,
      Map<String, String> problems) {

    static final Snapshot EMPTY = new Snapshot(Map.of(), State.NOT_READ, null, Set.of(), Set.of(), Map.of());

    Snapshot withState(State newState, Instant newLastConfirmed) {
      return new Snapshot(logins, newState, newLastConfirmed, invalid, conflicting, problems);
    }
  }
}
