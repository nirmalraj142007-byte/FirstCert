package firstcert.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.hankcs.algorithm.AhoCorasickDoubleArrayTrie;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

class SpikeProperties {

  private static String reverse(String s) {
    return new StringBuilder(s).reverse().toString();
  }

  @Property
  void reversingTwiceIsIdentity(@ForAll String s) {
    assertEquals(s, reverse(reverse(s)));
  }

  @Test
  void ahoCorasickFindsKeywords() {
    Map<String, String> keywords = new TreeMap<>();
    for (String k : List.of("paypal", "apple", "login")) {
      keywords.put(k, k);
    }
    AhoCorasickDoubleArrayTrie<String> trie = new AhoCorasickDoubleArrayTrie<>();
    trie.build(keywords);
    List<AhoCorasickDoubleArrayTrie.Hit<String>> hits =
        trie.parseText("secure-paypal-login.example");
    assertEquals(List.of("paypal", "login"), hits.stream().map(h -> h.value).toList());
  }

  @Tag("fuzz")
  @Property
  void fuzzReversalPreservesLength(@ForAll String s) {
    assertEquals(s.length(), reverse(s).length());
  }

  @Tag("stress")
  @Test
  void stressManyReversals() {
    String s = "firstcert".repeat(1000);
    for (int i = 0; i < 1000; i++) {
      s = reverse(s);
    }
    assertEquals("firstcert".repeat(1000), s);
  }
}
