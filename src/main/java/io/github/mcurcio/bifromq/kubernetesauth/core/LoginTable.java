package io.github.mcurcio.bifromq.kubernetesauth.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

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
 *   <li>Mass-removal hold: when the logins leaving within a trailing {@link #HOLD_WINDOW} would
 *       reach max({@link #HOLD_MIN_REMOVALS}, ceil({@link #HOLD_SHARE} × the table's size at the
 *       window's start)), that removal and the later ones in the window are held: the login keeps
 *       its last valid record. A hold ends only when its login comes back, or with a new table (a
 *       pod restart: the first full read has no hold).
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

  public static final Duration HOLD_WINDOW = Duration.ofSeconds(60);
  public static final int HOLD_MIN_REMOVALS = 2;
  public static final double HOLD_SHARE = 0.5;

  private final Clock clock;
  private final Object lock = new Object();

  // Guarded by lock.
  private final Map<String, Validation> objects = new HashMap<>();
  private final Map<String, LoginRecord> held = new HashMap<>();
  private final Deque<Instant> departures = new ArrayDeque<>();
  private final Deque<SizeChange> sizeChanges = new ArrayDeque<>();
  private int sizeBeforeChanges;

  private volatile Snapshot snapshot = Snapshot.EMPTY;

  public LoginTable(Clock clock) {
    this.clock = clock;
  }

  /** A full read: every object in the namespace, keyed by namespace/name. */
  public void replaceAll(Map<String, Map<String, Object>> specsByKey, Instant at) {
    synchronized (lock) {
      boolean firstRead = snapshot.state == State.NOT_READ;
      objects.clear();
      specsByKey.forEach((key, spec) -> objects.put(key, LoginValidator.validate(spec)));
      publish(at, firstRead, State.CONFIRMED, at);
    }
  }

  /** A watch event: the object was added or changed. Ignored before the first full read. */
  public void upsert(String objectKey, Map<String, Object> spec, Instant at) {
    synchronized (lock) {
      if (snapshot.state == State.NOT_READ) {
        return;
      }
      objects.put(objectKey, LoginValidator.validate(spec));
      publish(at, false, snapshot.state, snapshot.lastConfirmed);
    }
  }

  /** A watch event: the object was deleted. Ignored before the first full read. */
  public void remove(String objectKey, Instant at) {
    synchronized (lock) {
      if (snapshot.state == State.NOT_READ || objects.remove(objectKey) == null) {
        return;
      }
      publish(at, false, snapshot.state, snapshot.lastConfirmed);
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

  /** How many logins the table holds (held removals included). */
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

  /** Client ids whose removal is held: they keep their last valid record. */
  public Set<String> heldRemovals() {
    return snapshot.held;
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
  private void publish(Instant at, boolean firstRead, State state, Instant lastConfirmed) {
    Map<String, List<String>> keysByClient = new HashMap<>();
    Map<String, LoginRecord> recordByClient = new HashMap<>();
    Set<String> invalid = new TreeSet<>();
    objects.forEach(
        (key, validation) -> {
          if (validation instanceof Validation.Valid valid) {
            String clientId = valid.record().clientId();
            keysByClient.computeIfAbsent(clientId, c -> new ArrayList<>()).add(key);
            recordByClient.put(clientId, valid.record());
          } else {
            invalid.add(key);
          }
        });
    Map<String, LoginRecord> resolved = new HashMap<>();
    Set<String> conflicting = new TreeSet<>();
    keysByClient.forEach(
        (clientId, keys) -> {
          if (keys.size() == 1) {
            resolved.put(clientId, recordByClient.get(clientId));
          } else {
            conflicting.addAll(keys);
          }
        });

    Map<String, LoginRecord> previous = snapshot.logins;
    if (firstRead) {
      held.clear();
      departures.clear();
      sizeChanges.clear();
      sizeBeforeChanges = resolved.size();
    } else {
      // A held login whose object is back is released: its new record wins.
      held.keySet().removeIf(resolved::containsKey);
      Set<String> leaving = new TreeSet<>(previous.keySet());
      leaving.removeAll(resolved.keySet());
      leaving.removeAll(held.keySet());
      if (!leaving.isEmpty()) {
        Instant windowStart = at.minus(HOLD_WINDOW);
        while (!departures.isEmpty() && !departures.peekFirst().isAfter(windowStart)) {
          departures.removeFirst();
        }
        int threshold =
            Math.max(HOLD_MIN_REMOVALS, (int) Math.ceil(HOLD_SHARE * sizeAt(windowStart)));
        for (String clientId : leaving) {
          if (departures.size() + 1 >= threshold) {
            held.put(clientId, previous.get(clientId));
          }
          departures.addLast(at);
        }
      }
    }

    Map<String, LoginRecord> logins = new HashMap<>(resolved);
    held.forEach(logins::putIfAbsent);
    if (logins.size() != previous.size() || firstRead) {
      sizeChanges.addLast(new SizeChange(at, logins.size()));
    }
    snapshot =
        new Snapshot(
            Collections.unmodifiableMap(logins),
            state,
            lastConfirmed,
            Collections.unmodifiableSet(invalid),
            Collections.unmodifiableSet(conflicting),
            Collections.unmodifiableSet(new TreeSet<>(held.keySet())));
  }

  // Called with lock held. The table's size at `start`; forgets changes at or before it.
  private int sizeAt(Instant start) {
    while (!sizeChanges.isEmpty() && !sizeChanges.peekFirst().at.isAfter(start)) {
      sizeBeforeChanges = sizeChanges.removeFirst().sizeAfter;
    }
    return sizeBeforeChanges;
  }

  private record SizeChange(Instant at, int sizeAfter) {}

  private record Snapshot(
      Map<String, LoginRecord> logins,
      State state,
      Instant lastConfirmed,
      Set<String> invalid,
      Set<String> conflicting,
      Set<String> held) {

    static final Snapshot EMPTY =
        new Snapshot(Map.of(), State.NOT_READ, null, Set.of(), Set.of(), Set.of());

    Snapshot withState(State newState, Instant newLastConfirmed) {
      return new Snapshot(logins, newState, newLastConfirmed, invalid, conflicting, held);
    }
  }
}
