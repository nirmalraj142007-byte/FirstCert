package firstcert.app.detect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import firstcert.app.detect.Detectors.Detector;
import firstcert.app.detect.Detectors.Dnstwist;
import firstcert.app.detect.Detectors.EntryContext;
import firstcert.app.detect.Detectors.FirstCert;
import firstcert.app.detect.Detectors.PhishingCatcher;
import firstcert.app.pipeline.AlertCandidate;
import firstcert.app.pipeline.CertificateMatcher;
import firstcert.app.pipeline.PipelineFixtures;
import firstcert.core.normalize.Normalizer;
import firstcert.phishingcatcher.PhishingCatcherScorer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Worked examples; scripts/compare_java_python.py compares whole slices with the originals. */
class DetectorsTest {
  private static final Path TOP500 = Path.of("../baselines/top500/top500-v1.txt");
  private static final Path DNSTWIST = Path.of("../baselines/dnstwist/permutations-v1.txt.gz");

  private final PhishingCatcherScorer original = new PhishingCatcherScorer();
  private final Detector top500 = PhishingCatcher.withTop500(TOP500, 65);

  private static EntryContext entry(boolean letsEncrypt, String... names) {
    return new EntryContext(
        "log",
        7,
        new byte[] {1},
        1_798_761_600_000L,
        CertificateMatcher.different(new Normalizer(), List.of(names)).names(),
        letsEncrypt);
  }

  private static double score(Detector d, String name) {
    return d.evaluate(entry(false, name)).stream()
        .mapToDouble(AlertCandidate::score)
        .findFirst()
        .orElse(0);
  }

  @Test
  void phishingCatcherKeepsItsOwnScoreAndItsPointsForLetsEncrypt() {
    String name = "paypal-login-secure.example.com";
    int points = original.score(name);
    assertTrue(points >= 100, "a name it reports: " + points);
    Detector pc = PhishingCatcher.original(points);
    AlertCandidate a = pc.evaluate(entry(false, name)).getFirst();
    assertEquals(points, a.score());
    assertEquals(1, a.detector());
    assertEquals("example.com", a.registrable());
    assertEquals(AlertCandidate.NO_BRAND, a.brandId());
    assertNull(a.match());
    assertEquals(points + 10, pc.evaluate(entry(true, name)).getFirst().score());

    Detector higher = PhishingCatcher.original(points + 1);
    assertEquals(List.of(), higher.evaluate(entry(false, name)));
    assertEquals(1, higher.evaluate(entry(true, name)).size());
  }

  @Test
  void aBrandOfTheListCountsSeventyPointsAndSoDoesATypoOfIt() {
    // phishing_catcher does not know roblox: 70 for the brand, 70 for the word one edit away.
    assertEquals(
        original.score("roblox-gift.pages.dev") + 70, score(top500, "roblox-gift.pages.dev"));
    assertEquals(
        original.score("robloxx-gift.pages.dev") + 70 + 70,
        score(top500, "robloxx-gift.pages.dev"));
    assertEquals(
        original.score("robox-gift-card.pages.dev") + 70,
        score(top500, "robox-gift-card.pages.dev"));
  }

  @Test
  void aBrandThatTheOriginalHasWithFewerPointsIsRaisedToSeventy() {
    // apple has 30 points in the original, google 60; both had no typo rule.
    assertEquals(
        original.score("apple-id-check.pages.dev") + 40, score(top500, "apple-id-check.pages.dev"));
    assertEquals(
        original.score("gooogle-id-check.pages.dev") + 70,
        score(top500, "gooogle-id-check.pages.dev"));
    // paypal has 70 already.
    assertEquals(
        original.score("paypal-id-check.pages.dev"), score(top500, "paypal-id-check.pages.dev"));
    assertEquals(
        original.score("paypol-id-check.pages.dev"), score(top500, "paypol-id-check.pages.dev"));
  }

  @Test
  void theEditedTableChangesNothingElse() {
    Detector same = PhishingCatcher.withTop500(Path.of("/dev/null"), 65);
    for (String name : List.of("paypal-login.example.com", "apple-id-check-now.example.tk")) {
      assertEquals(original.score(name), score(same, name));
    }
  }

  @Test
  void dnstwistFindsTheRegistrableDomainOnly(@TempDir Path dir) throws IOException {
    Path file = dir.resolve("names.txt.gz");
    try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(file))) {
      out.write(
          "# header\npaypa1.com\t1\nxn--pypal-4ve.com\t91\n".getBytes(StandardCharsets.UTF_8));
    }
    Detector d = new Dnstwist(PermutationSet.read(file));
    List<AlertCandidate> found =
        d.evaluate(entry(false, "www.paypa1.com", "paypa1.com", "paypa1.com.example.org"));
    assertEquals(1, found.size());
    assertEquals("paypa1.com", found.getFirst().registrable());
    assertEquals(3, found.getFirst().detector());
    assertEquals(2, found.getFirst().score()); // 1 + 1 / log10(1 + 9)
    assertEquals(1.5, score(d, "login.xn--pypal-4ve.com")); // 1 + 1 / log10(91 + 9)
    assertEquals(0, score(d, "paypal.com"));
  }

  /** Every 50th name of the file that replays use, or a name there could never be found. */
  @Test
  void thePermutationsAreRegistrableDomains() throws IOException {
    Normalizer normalizer = new Normalizer();
    PermutationSet all = PermutationSet.read(DNSTWIST);
    int names = 0;
    try (BufferedReader in =
        new BufferedReader(
            new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(DNSTWIST)), StandardCharsets.UTF_8))) {
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        if (line.startsWith("#") || names++ % 50 != 0) {
          continue;
        }
        String[] fields = line.split("\t", -1);
        var same = CertificateMatcher.different(normalizer, List.of(fields[0])).names();
        assertEquals(1, same.size(), line);
        assertEquals(fields[0], same.getFirst().registrable());
        assertEquals(Integer.parseInt(fields[1]), all.rank(fields[0]), line);
      }
    }
    assertEquals(names, all.size());
  }

  @Test
  void firstCertGivesWhatItsMatcherGives() {
    CertificateMatcher matcher =
        new CertificateMatcher(PipelineFixtures.INDEX, PipelineFixtures.SCORER);
    FirstCert d = new FirstCert(matcher);
    List<AlertCandidate> found = d.evaluate(entry(true, "paypal-login.pages.dev"));
    assertTrue(found.stream().anyMatch(a -> a.score() >= d.floor()), found.toString());
    assertTrue(found.stream().allMatch(a -> a.detector() == 0 && a.brandId() >= 0));
  }

  @Test
  void theNamesOfAJobGiveTheDetectorsAndTheirFloors() {
    CertificateMatcher matcher =
        new CertificateMatcher(PipelineFixtures.INDEX, PipelineFixtures.SCORER);
    List<Detector> all = Detectors.of(Detectors.ALL, matcher, TOP500, DNSTWIST);
    assertEquals(
        List.of("0 " + matcher.scoreFloor(), "1 100.0", "2 120.0", "3 0.0"),
        all.stream().map(d -> d.id() + " " + d.floor()).toList());
    assertEquals(
        List.of("1 80.0"),
        Detectors.of("pc:80", matcher, TOP500, DNSTWIST).stream()
            .map(d -> d.id() + " " + d.floor())
            .toList());
    for (String bad :
        List.of(
            "",
            "all",
            "pc",
            "pc:",
            "pc:64",
            "pc:1000",
            "pc:80,pc:90",
            "firstcert:2",
            "dnstwist:5",
            "firstcert,",
            "pc:80:90",
            "pc_top500")) {
      assertThrows(IllegalArgumentException.class, () -> Detectors.check(bad), bad);
    }
  }
}
