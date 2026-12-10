package io.github.mcurcio.bifromq.k8s.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TopicFiltersTest {

  private static boolean matches(String filter, String topic) {
    return TopicFilters.matches(TopicLevels.of(filter), TopicLevels.of(topic));
  }

  private static boolean covers(String outer, String inner) {
    return TopicFilters.covers(TopicLevels.of(outer), TopicLevels.of(inner));
  }

  private static boolean intersects(String a, String b) {
    return TopicFilters.intersects(TopicLevels.of(a), TopicLevels.of(b));
  }

  // ---- grammar -----------------------------------------------------------------------------

  @ParameterizedTest
  @ValueSource(
      strings = {
        "#", "+", "a", "a/b", "a/+", "a/#", "+/#", "+/+", "a/+/b/#", "/", "//", "/a", "a/", "a//b",
        "/#", "+/", "$SYS/#", "$share/g/a", "a$/b$", "a b/c", "😀/+", "x"
      })
  void wellFormedFilters(String filter) {
    assertTrue(TopicFilters.isFilter(filter), filter);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "a+", "+a", "a#", "#a", "#/a", "a/#/b", "a/#/", "a/b#", "a/+b", "++", "##", "a\0b"})
  void malformedFilters(String filter) {
    assertFalse(TopicFilters.isFilter(filter), filter);
  }

  @Test
  void nullIsNeitherFilterNorTopic() {
    assertFalse(TopicFilters.isFilter(null));
    assertFalse(TopicFilters.isTopic(null));
  }

  @Test
  void topicNames() {
    for (String ok : List.of("a", "/", "a/b", "/a", "a/", "a//b", "$SYS/x", "a b", "😀")) {
      assertTrue(TopicFilters.isTopic(ok), ok);
    }
    for (String bad : List.of("", "+", "#", "a/+", "a/#", "a+", "a\0")) {
      assertFalse(TopicFilters.isTopic(bad), bad);
    }
  }

  @Test
  void thePatternAndIsFilterAgree() {
    Pattern pattern = Pattern.compile(TopicFilters.FILTER_PATTERN);
    List<String> corpus = new ArrayList<>(filters());
    corpus.addAll(
        List.of("a+", "+a", "a#", "#a", "#/a", "a/#/b", "a/#/", "a/b#", "a/+b", "++", "##", "a\0b", "#/#", "+/#/+", "/#/"));
    for (String f : corpus) {
      assertEquals(pattern.matcher(f).matches(), TopicFilters.isFilter(f), f);
    }
  }

  @Test
  void aFilterOfManyLevelsIsCheckedWithoutRecursion() {
    // The pattern recurses once per level; isFilter must not, whatever the broker's length limit.
    assertTrue(TopicFilters.isFilter("/".repeat(200_000)));
    assertTrue(TopicFilters.isFilter("/".repeat(200_000) + "#"));
    assertFalse(TopicFilters.isFilter("/".repeat(200_000) + "a#"));
  }

  // ---- shared subscriptions ----------------------------------------------------------------

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "a/#             | a/#",
        "$share          | $share",
        "$SYS/x          | $SYS/x",
        "$share/g/a/#    | a/#",
        "$oshare/g/+     | +",
        "$share/g/$SYS/# | $SYS/#",
        "$share/g//a     | /a",
        "$share/g/$share/h/a | $share/h/a",
      })
  void theFilterASubscriptionReceivesFrom(String subscription, String filter) {
    assertEquals(Optional.of(filter), TopicFilters.subscribedFilter(subscription), subscription);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"", "a#", "$share/", "$share/g", "$share//a", "$share/g/", "$share/g+/a", "$share/#/a", "$share/g/a#", "$oshare/", "$share/g\0/a"})
  void malformedSubscriptions(String subscription) {
    assertEquals(Optional.empty(), TopicFilters.subscribedFilter(subscription), subscription);
  }

  // ---- matches -----------------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "a       | a",
        "a/b     | a/b",
        "+       | a",
        "+/b     | a/b",
        "a/+     | a/b",
        "#       | a",
        "#       | a/b/c",
        "#       | /",
        "a/#     | a",
        "a/#     | a/b",
        "a/#     | a/b/c",
        "+/#     | a",
        "+/+     | /",
        "/+      | /a",
        "/#      | /a/b",
        "a//b    | a//b",
        "a/+/b   | a//b",
        "$SYS/#  | $SYS",
        "$SYS/#  | $SYS/broker",
        "$SYS/+  | $SYS/x",
        "a/$x    | a/$x",
        "a/+     | a/$x",
        "a/#     | a/$x/y",
      })
  void matching(String filter, String topic) {
    assertTrue(matches(filter, topic), filter + " ~ " + topic);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "a       | b",
        "a       | a/b",
        "a/b     | a",
        "a       | A",
        "+       | a/b",
        "+       | /",
        "a/+     | a",
        "a/+     | a/b/c",
        "a/#     | ab",
        "a/#     | b/a",
        "a/b/#   | a",
        "a//b    | a/b",
        "/+      | a",
        "#       | $SYS",
        "#       | $SYS/x",
        "+       | $x",
        "+/#     | $SYS/x",
        "+/x     | $a/x",
        "$SYS/#  | SYS/x",
      })
  void notMatching(String filter, String topic) {
    assertFalse(matches(filter, topic), filter + " !~ " + topic);
  }

  @Test
  void longTopicsAtTheEdge() {
    String level = "x".repeat(255);
    assertTrue(matches("+", level));
    assertTrue(matches(level, level));
    assertFalse(matches(level, level + "x"));
    String deep = String.join("/", Collections.nCopies(200, "a"));
    assertTrue(matches("#", deep));
    assertTrue(matches(deep, deep));
    assertTrue(matches(deep + "/#", deep));
    assertFalse(matches(deep + "/+", deep));
  }

  // ---- covers ------------------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "#       | #",
        "#       | a",
        "#       | a/#",
        "#       | +/#",
        "#       | /",
        "a/#     | a",
        "a/#     | a/#",
        "a/#     | a/b/#",
        "a/#     | a/+",
        "a/#     | a/+/#",
        "a/+     | a/b",
        "a/+     | a/+",
        "+/+     | a/+",
        "+/+     | +/b",
        "+       | +",
        "a       | a",
        "+/#     | a/b/c",
        "+/#     | +",
        "+/#     | #",
        "$SYS/#  | $SYS/+",
        "$SYS/#  | $SYS",
        "a/+/#   | a/$x/#",
        "/+/#    | /#",
        "+/+/#   | /#",
        "/#      | /+/#",
      })
  void covering(String outer, String inner) {
    assertTrue(covers(outer, inner), outer + " covers " + inner);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "a       | #",
        "a       | +",
        "a/+     | a/#",
        "a/+     | a",
        "a/+     | a/+/b",
        "a/b     | a/+",
        "a       | a/#",
        "a/#     | #",
        "a/#     | +",
        "a/#     | b/#",
        "+       | #",
        "+       | +/+",
        "+/+     | +",
        "a/b/#   | a/#",
        "a/b/#   | a",
        "#       | $SYS/#",
        "#       | $SYS",
        "+/#     | $SYS/x",
        "+/b     | $SYS/b",
        "+       | $x",
        "$SYS/+  | $SYS/#",
        "a//b    | a/b",
      })
  void notCovering(String outer, String inner) {
    assertFalse(covers(outer, inner), outer + " does not cover " + inner);
  }

  // ---- intersects --------------------------------------------------------------------------

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "#       | a",
        "#       | #",
        "a/#     | a",
        "a       | a/#",
        "a/+     | +/b",
        "+       | a",
        "+/#     | a/b",
        "a/b/#   | a/+/c",
        "+       | x/#",
        "$SYS/#  | $SYS/+",
        "$SYS/+  | $SYS/x",
        "a//#    | a/+/b",
      })
  void intersecting(String a, String b) {
    assertTrue(intersects(a, b), a + " meets " + b);
    assertTrue(intersects(b, a), b + " meets " + a + " (symmetric)");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "a       | b",
        "a/+     | a",
        "a/+     | a/b/c",
        "a/#     | b/#",
        "a/b     | a/c",
        "+       | a/b",
        "+/+     | x",
        "#       | $SYS/#",
        "+       | $x",
        "+/#     | $SYS",
        "$a/#    | $b/#",
        "a/b/#   | a/c/#",
        "/#      | +",
      })
  void disjoint(String a, String b) {
    assertFalse(intersects(a, b), a + " misses " + b);
    assertFalse(intersects(b, a), b + " misses " + a + " (symmetric)");
  }

  // ---- covers and intersects agree with matches, exhaustively ------------------------------

  /** Filter levels: a literal, a '$' literal, an empty level and '+'; a final '#' is added below. */
  private static final List<String> FILTER_LEVELS = List.of("a", "$x", "", "+");

  /** Topic levels: the same literals and one ("z") no filter names, so '+' can be told from them. */
  private static final List<String> TOPIC_LEVELS = List.of("a", "$x", "", "z");

  private static List<String> joined(List<String> alphabet, int maxLevels) {
    List<String> out = new ArrayList<>();
    List<String> layer = List.of("");
    for (int n = 1; n <= maxLevels; n++) {
      List<String> next = new ArrayList<>();
      for (String prefix : layer) {
        for (String level : alphabet) {
          next.add(n == 1 ? level : prefix + "/" + level);
        }
      }
      // A single empty level is the empty string: neither a filter nor a topic.
      next.stream().filter(x -> !x.isEmpty()).forEach(out::add);
      layer = next;
    }
    return out;
  }

  private static List<String> filters() {
    List<String> plain = joined(FILTER_LEVELS, 3);
    List<String> out = new ArrayList<>(plain);
    out.add("#");
    out.add("/#");
    for (String f : plain) {
      out.add(f + "/#");
    }
    return out;
  }

  @Test
  void coversAndIntersectsAgreeWithMatchesOverEveryTopic() {
    List<String> filters = filters();
    // One level deeper than the longest filter, so every '#' and every length difference shows.
    List<String> topics = joined(TOPIC_LEVELS, 5);
    for (String f : filters) {
      assertTrue(TopicFilters.isFilter(f), f);
    }
    boolean[][] matched = new boolean[filters.size()][topics.size()];
    for (int i = 0; i < filters.size(); i++) {
      for (int t = 0; t < topics.size(); t++) {
        matched[i][t] = matches(filters.get(i), topics.get(t));
      }
    }
    for (int i = 0; i < filters.size(); i++) {
      for (int j = 0; j < filters.size(); j++) {
        boolean subset = true;
        boolean shared = false;
        for (int t = 0; t < topics.size(); t++) {
          subset &= !matched[j][t] || matched[i][t];
          shared |= matched[i][t] && matched[j][t];
        }
        String a = filters.get(i);
        String b = filters.get(j);
        assertEquals(subset, covers(a, b), a + " covers " + b);
        assertEquals(shared, intersects(a, b), a + " meets " + b);
      }
    }
  }
}
