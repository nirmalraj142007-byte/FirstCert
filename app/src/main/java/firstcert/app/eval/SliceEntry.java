package firstcert.app.eval;

import java.util.List;

/**
 * What tuning needs of one log entry.
 *
 * @param index position in the log
 * @param timeMillis the entry's timestamp
 * @param leafHash RFC 6962 leaf hash
 * @param names dNSNames, or the CN of a certificate without a subjectAltName, as written
 */
@SuppressWarnings("ArrayRecordComponent") // equals() compares the leaf hash by identity
public record SliceEntry(long index, long timeMillis, byte[] leafHash, List<String> names) {
  public SliceEntry {
    names = List.copyOf(names);
  }
}
