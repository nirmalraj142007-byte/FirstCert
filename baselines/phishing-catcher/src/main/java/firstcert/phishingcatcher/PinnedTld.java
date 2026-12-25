// SPDX-License-Identifier: GPL-3.0-only
// Follows get_tld() of the Python package tld 0.7.9 (Artur Barseghyan, MPL 1.1/GPL 2.0/LGPL 2.1+).
package firstcert.phishingcatcher;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What {@code tld.get_tld(domain, as_object=True, fail_silently=True, fix_protocol=True)} returns,
 * with the suffix list that ships in the pinned package. Guava must not be used here, because it
 * differs in four ways:
 *
 * <ul>
 *   <li>its list is years newer (the pinned one has no {@code pages.dev}, for example);
 *   <li>an exception rule such as {@code !www.ck} is taken as a suffix itself, not as a domain
 *       below {@code ck};
 *   <li>a name that is itself a suffix gives its first label as the domain;
 *   <li>names Guava refuses, such as {@code *.com} or {@code pay_pal.com}, are split like others.
 * </ul>
 */
final class PinnedTld {
  private final Set<String> rules;

  private PinnedTld(Set<String> rules) {
    this.rules = rules;
  }

  static PinnedTld load() {
    try (InputStream in = PhishingCatcherScorer.resource("suffixes.dat");
        BufferedReader lines =
            new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      return new PinnedTld(
          lines
              .lines()
              .filter(l -> !l.isEmpty() && l.charAt(0) != '/')
              .map(String::strip)
              .collect(Collectors.toUnmodifiableSet()));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read suffixes.dat", e);
    }
  }

  /**
   * {@code subdomain + "." + domain} without the suffix, or the name unchanged if no rule matches.
   * Without a subdomain the result starts with a dot, as in the original.
   */
  String withoutSuffix(String domain) {
    String[] parts = host(domain).split("\\.", -1);
    if (parts.length == 1 && parts[0].isEmpty()) {
      return domain;
    }
    for (int i = 0; i < parts.length; i++) {
      String match = join(parts, i, parts.length);
      String wildcard = i + 1 < parts.length ? "*." + join(parts, i + 1, parts.length) : "*";
      if (rules.contains(match) || rules.contains(wildcard) || rules.contains("!" + match)) {
        int suffixStart = Math.max(1, i);
        return join(parts, 0, suffixStart - 1) + "." + parts[suffixStart - 1];
      }
    }
    return domain;
  }

  /** The host as urlparse sees it after {@code https://}, up to the first colon. */
  private static String host(String domain) {
    String rest = domain;
    for (String protocol : new String[] {"http://", "https://"}) {
      if (domain.startsWith(protocol)) {
        rest = domain.substring(protocol.length());
      }
    }
    int end = 0;
    while (end < rest.length() && "/?#:".indexOf(rest.charAt(end)) < 0) {
      end++;
    }
    return rest.substring(0, end);
  }

  private static String join(String[] parts, int from, int to) {
    return String.join(".", Arrays.asList(parts).subList(from, to));
  }
}
