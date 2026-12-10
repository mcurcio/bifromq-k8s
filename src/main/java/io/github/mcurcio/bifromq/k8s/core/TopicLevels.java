package io.github.mcurcio.bifromq.k8s.core;

/**
 * A topic name or topic filter split into its levels, so that a filter checked against many topics
 * (every delivery re-asks the ACL) is split once. Equal when the text is.
 */
public final class TopicLevels {

  private static final String SEPARATOR = "/";

  private final String text;
  private final String[] levels;
  private final String[] topicLevels;

  private TopicLevels(String text) {
    this.text = text;
    this.levels = split(text);
    this.topicLevels = topicLevels(text, levels);
  }

  public static TopicLevels of(String text) {
    return new TopicLevels(text);
  }

  static String[] split(String text) {
    return text.split(SEPARATOR, -1);
  }

  /** The levels as written. */
  String[] levels() {
    return levels;
  }

  /**
   * A filter's levels, rewritten so a final '#' cannot stand for no topic. '#' taking no level
   * leaves zero levels after "#" and the empty string after "/#", and neither is a topic; so
   * "#" matches exactly what "+/#" does, and "/#" exactly what "/+/#" does.
   */
  String[] topicLevels() {
    return topicLevels;
  }

  private static String[] topicLevels(String text, String[] levels) {
    if (text.equals(TopicFilters.MULTI_LEVEL)) {
      return new String[] {TopicFilters.SINGLE_LEVEL, TopicFilters.MULTI_LEVEL};
    }
    if (text.equals(SEPARATOR + TopicFilters.MULTI_LEVEL)) {
      return new String[] {"", TopicFilters.SINGLE_LEVEL, TopicFilters.MULTI_LEVEL};
    }
    return levels;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof TopicLevels t && t.text.equals(text);
  }

  @Override
  public int hashCode() {
    return text.hashCode();
  }

  @Override
  public String toString() {
    return text;
  }
}
