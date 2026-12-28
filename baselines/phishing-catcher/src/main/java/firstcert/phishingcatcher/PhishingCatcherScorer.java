// SPDX-License-Identifier: GPL-3.0-only
// Port of score_domain() in catch_phishing.py, Copyright (c) 2017 @x0rz,
// https://github.com/x0rz/phishing_catcher at 089208e3b8f052d494767c066866e80869add0cf.
// Changed: translated to Java in December 2026.
package firstcert.phishingcatcher;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.IDN;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Baseline: the score that phishing_catcher gives a certificate name, equal to the original's for
 * the domains in {@code expected_scores.csv} (see {@code scripts/pc_diff.py}). Thread-safe.
 *
 * <p>The original's callback, not its {@code score_domain}, lowercases the name first and adds 10
 * points when the issuer is Let's Encrypt; both are left to the caller here too. It reports names
 * from 65 points on.
 */
public final class PhishingCatcherScorer {
  private static final Set<String> FAKE_TLD_WORDS = Set.of("com", "net", "org");
  private static final Set<String> GENERIC_WORDS = Set.of("email", "mail", "cloud");
  private static final int STRONG_KEYWORD = 70;

  private final PinnedTld tld = PinnedTld.load();
  private final Map<String, Integer> keywords = new LinkedHashMap<>();
  private final List<int[]> strongKeywords = new ArrayList<>();
  private final List<String> tlds = new ArrayList<>();
  private final Map<Integer, String> confusables = new LinkedHashMap<>();

  /** Reads the tables converted from the original, which are part of this module. */
  public PhishingCatcherScorer() {
    this(Map.of());
  }

  /**
   * The original with more keywords.
   *
   * @param more words and their points; a word of the original keeps its own
   */
  public PhishingCatcherScorer(Map<String, Integer> more) {
    JsonNode rules;
    try (InputStream in = resource("rules.json")) {
      rules = new ObjectMapper().readTree(in);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read rules.json", e);
    }
    rules
        .path("keywords")
        .properties()
        .forEach(e -> keywords.put(e.getKey(), e.getValue().asInt()));
    more.forEach(keywords::putIfAbsent);
    rules.path("tlds").forEach(t -> tlds.add(t.asText()));
    rules
        .path("confusables")
        .properties()
        .forEach(e -> confusables.put(e.getKey().codePointAt(0), e.getValue().asText()));
    keywords.forEach((word, points) -> {
      if (points >= STRONG_KEYWORD) {
        strongKeywords.add(word.codePoints().toArray());
      }
    });
  }

  static InputStream resource(String name) {
    InputStream in = PhishingCatcherScorer.class.getResourceAsStream(name);
    if (in == null) {
      throw new IllegalStateException("missing resource " + name);
    }
    return in;
  }

  /**
   * The higher the score, the more suspicious the name.
   *
   * @param name a certificate name in lowercase, wildcard label included
   */
  public int score(String name) {
    String domain = name;
    int score = 0;
    for (String t : tlds) {
      if (domain.endsWith(t)) {
        score += 20;
      }
    }

    // Remove initial '*.' for wildcard certificates
    if (domain.startsWith("*.")) {
      domain = domain.substring(2);
    }

    // Remove the TLD to catch an inner TLD in a subdomain (paypal.com.domain.com)
    domain = tld.withoutSuffix(domain);

    // Higher entropy is kind of suspicious. Python's round() takes halves to the even neighbour,
    // as Math.rint does and Math.round does not.
    score += (int) Math.rint(entropy(domain) * 10);

    // Remove lookalike characters
    domain = unconfuse(domain);

    List<String> words = words(domain);

    // Detect a fake .com (*.com-account-management.info)
    if (FAKE_TLD_WORDS.contains(words.getFirst())) {
      score += 10;
    }

    for (Map.Entry<String, Integer> keyword : keywords.entrySet()) {
      if (domain.contains(keyword.getKey())) {
        score += keyword.getValue();
      }
    }

    // Levenshtein distance 1 to a strong keyword (paypol), for every pair of keyword and word
    for (int[] keyword : strongKeywords) {
      for (String word : words) {
        if (!GENERIC_WORDS.contains(word) && isOneEditApart(word.codePoints().toArray(), keyword)) {
          score += 70;
        }
      }
    }

    // Lots of '-' (www.paypal-datacenter.com-acccount-alert.com)
    int hyphens = count(domain, '-');
    if (!domain.contains("xn--") && hyphens >= 4) {
      score += hyphens * 3;
    }

    // Deeply nested subdomains (www.paypal.com.security.accountupdate.gq)
    int dots = count(domain, '.');
    if (dots >= 3) {
      score += dots * 3;
    }
    return score;
  }

  /**
   * Shannon entropy, with the original's operations in the original's order (characters by first
   * occurrence), so that the rounding of doubles is the same.
   */
  private static double entropy(String s) {
    Map<Integer, Integer> counts = new LinkedHashMap<>();
    s.codePoints().forEach(c -> counts.merge(c, 1, Integer::sum));
    int length = s.codePointCount(0, s.length());
    double sum = 0;
    for (int count : counts.values()) {
      double p = (double) count / length;
      sum += p * Math.log(p) / Math.log(2.0);
    }
    return -sum;
  }

  private String unconfuse(String domain) {
    String decoded = domain.startsWith("xn--") ? decodeIdna(domain) : domain;
    StringBuilder out = new StringBuilder();
    decoded
        .codePoints()
        .forEach(c -> {
          String ascii = confusables.get(c);
          if (ascii == null) {
            out.appendCodePoint(c);
          } else {
            out.append(ascii);
          }
        });
    return out.toString();
  }

  /**
   * {@code domain.encode('idna').decode('idna')}, which is IDNA 2003 like {@link IDN}. Where the
   * original raises an error it gives no score at all; here such a label stays as it is, so that
   * the baseline still ranks the name.
   */
  private static String decodeIdna(String domain) {
    return IDN.toUnicode(domain, IDN.ALLOW_UNASSIGNED);
  }

  /** {@code re.split("\W+", s)}: an empty first or last word is kept. */
  private static List<String> words(String s) {
    List<String> words = new ArrayList<>();
    StringBuilder word = new StringBuilder();
    boolean inSeparator = false;
    for (int c : s.codePoints().toArray()) {
      if (isWordCharacter(c)) {
        word.appendCodePoint(c);
        inSeparator = false;
      } else if (!inSeparator) {
        words.add(word.toString());
        word.setLength(0);
        inSeparator = true;
      }
    }
    words.add(word.toString());
    return words;
  }

  /** Python's {@code \w}: str.isalnum() or underscore. Unlike Java's, it excludes marks. */
  private static boolean isWordCharacter(int c) {
    int type = Character.getType(c);
    return c == '_'
        || Character.isLetter(c)
        || type == Character.DECIMAL_DIGIT_NUMBER
        || type == Character.LETTER_NUMBER
        || type == Character.OTHER_NUMBER;
  }

  /** Whether the Levenshtein distance is exactly 1. */
  static boolean isOneEditApart(int[] a, int[] b) {
    if (a.length > b.length) {
      return isOneEditApart(b, a);
    }
    if (b.length - a.length > 1) {
      return false;
    }
    int start = 0;
    while (start < a.length && a[start] == b[start]) {
      start++;
    }
    int end = 0;
    while (end < a.length - start && a[a.length - 1 - end] == b[b.length - 1 - end]) {
      end++;
    }
    // What is left between the common start and end: one character of b, and of a at most one.
    return b.length - start - end == 1;
  }

  private static int count(String s, char c) {
    return (int) s.chars().filter(x -> x == c).count();
  }
}
