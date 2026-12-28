package firstcert.core.normalize;

import com.google.common.net.InternetDomainName;
import com.ibm.icu.text.IDNA;
import com.ibm.icu.text.Normalizer2;
import com.ibm.icu.text.SpoofChecker;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Turns a raw certificate name into a {@link NormalizedName}. Thread-safe: the ICU instances are
 * immutable and there is no other state. Never throws; bad input is {@link Rejected}.
 */
public final class Normalizer {
  private static final int MAX_NAME = 253;
  private static final int MAX_LABEL = 63;

  private final IDNA idna =
      IDNA.getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII | IDNA.NONTRANSITIONAL_TO_UNICODE);
  private final SpoofChecker spoofChecker = new SpoofChecker.Builder().build();
  private final Normalizer2 nfd = Normalizer2.getNFDInstance();

  /** Normalizes one name. */
  public NormalizeResult normalize(String raw) {
    if (raw.isEmpty()) {
      return new Rejected(RejectReason.EMPTY, "empty name");
    }
    Rejected tooLong = checkLengths(raw);
    if (tooLong != null) {
      return tooLong;
    }
    boolean wildcard = raw.startsWith("*.");
    String name = wildcard ? raw.substring(2) : raw;
    if (name.endsWith(".")) {
      name = name.substring(0, name.length() - 1);
    }
    if (name.isEmpty()) {
      return new Rejected(RejectReason.EMPTY, "no labels");
    }

    List<String> ascii = new ArrayList<>();
    List<String> unicode = new ArrayList<>();
    for (String label : name.toLowerCase(Locale.ROOT).split("\\.", -1)) {
      // Plain ASCII labels skip IDNA: UTS #46 also rejects real host names such as r3---sn.
      if (isAscii(label) && !label.startsWith("xn--")) {
        ascii.add(label);
        unicode.add(label);
        continue;
      }
      IDNA.Info decodeInfo = new IDNA.Info();
      String decoded = idna.labelToUnicode(label, new StringBuilder(), decodeInfo).toString();
      if (decodeInfo.hasErrors()) {
        return new Rejected(RejectReason.INVALID_IDN, decodeInfo.getErrors().toString());
      }
      IDNA.Info encodeInfo = new IDNA.Info();
      String encoded = idna.labelToASCII(decoded, new StringBuilder(), encodeInfo).toString();
      if (encodeInfo.getErrors().contains(IDNA.Error.LABEL_TOO_LONG)) {
        // Punycode can be longer than the input.
        return new Rejected(RejectReason.LABEL_TOO_LONG, "over 63 characters as punycode");
      }
      if (encodeInfo.hasErrors()) {
        return new Rejected(RejectReason.INVALID_IDN, encodeInfo.getErrors().toString());
      }
      ascii.add(encoded);
      unicode.add(decoded);
    }

    // Guava would accept a trailing empty label, left over from "a.com..".
    if (ascii.contains("")) {
      return new Rejected(RejectReason.INVALID_SYNTAX, "empty label");
    }
    String asciiName = String.join(".", ascii);
    // Punycode can be longer than the input, so the name is checked again.
    tooLong = checkLengths(asciiName);
    if (tooLong != null) {
      return tooLong;
    }

    InternetDomainName domain;
    try {
      domain = InternetDomainName.from(asciiName);
    } catch (IllegalArgumentException e) {
      return new Rejected(RejectReason.INVALID_SYNTAX, "not a domain name");
    }
    if (!domain.isUnderPublicSuffix()) {
      return new Rejected(RejectReason.NO_PUBLIC_SUFFIX, "no registrable domain");
    }
    InternetDomainName registrable = domain.topPrivateDomain();
    int subdomains = domain.parts().size() - registrable.parts().size();
    return new Normalized(
        new NormalizedName(
            raw,
            asciiName,
            skeleton(String.join(".", unicode)),
            registrable.toString(),
            registrable.parts().get(0),
            domain.parts().subList(0, subdomains),
            wildcard));
  }

  /**
   * Whether the public suffix of a registrable domain is from the private part of the Public Suffix
   * List, as vercel.app and other shared hosting is.
   */
  public static boolean isPrivateSuffix(String registrable) {
    InternetDomainName domain = InternetDomainName.from(registrable);
    return domain.isTopPrivateDomain() && !domain.isTopDomainUnderRegistrySuffix();
  }

  private static @Nullable Rejected checkLengths(String name) {
    if (name.length() > MAX_NAME) {
      return new Rejected(RejectReason.TOO_LONG, name.length() + " characters");
    }
    int start = 0;
    for (int i = 0; i <= name.length(); i++) {
      if (i == name.length() || name.charAt(i) == '.') {
        if (i - start > MAX_LABEL) {
          return new Rejected(RejectReason.LABEL_TOO_LONG, (i - start) + " characters");
        }
        start = i + 1;
      }
    }
    return null;
  }

  private static boolean isAscii(String s) {
    return s.chars().allMatch(c -> c < 0x80);
  }

  /**
   * ASCII characters are kept: the ICU skeleton would turn paypal.com into paypal.corn. Only
   * non-ASCII characters are replaced, one at a time, and lose their accents and strokes. No
   * replacement contains a dot, so the skeleton has exactly the labels of the ASCII form.
   */
  private String skeleton(String unicodeName) {
    StringBuilder out = new StringBuilder(unicodeName.length());
    unicodeName
        .codePoints()
        .forEach(cp -> {
          if (cp < 0x80) {
            out.append((char) cp);
          } else {
            appendConfusable(out, cp);
          }
        });
    return out.toString();
  }

  private void appendConfusable(StringBuilder out, int codePoint) {
    String confusable = spoofChecker.getSkeleton(Character.toString(codePoint));
    // Marks are stripped after the ICU skeleton, which writes e.g. U+0142 as l plus an overlay.
    StringBuilder bare = new StringBuilder();
    nfd.normalize(confusable)
        .codePoints()
        .filter(c -> Character.getType(c) != Character.NON_SPACING_MARK)
        .forEach(bare::appendCodePoint);
    if (bare.indexOf(".") >= 0) {
      // E.g. U+A4F8 looks like a dot, which would split the label.
      out.append('?');
      return;
    }
    bare.toString()
        .toLowerCase(Locale.ROOT)
        .replace("rn", "m")
        .codePoints()
        .forEach(c -> out.append(isMatchable(c) ? (char) c : '?'));
  }

  private static boolean isMatchable(int c) {
    return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
  }
}
