package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import firstcert.ct.MalformedCheckpointException.Reason;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class CheckpointTest {
  // Example from c2sp.org/tlog-checkpoint.
  private static final String EXAMPLE =
      "example.com/behind-the-sofa\n"
          + "20852163\n"
          + "CsUYapGGPo4dkMgIAUqom/Xajj7h2fB2MPA3j2jxq2I=\n"
          + "\n"
          + "\u2014 example.com/behind-the-sofa"
          + " Az3grlgtzPICa5OS8npVmf1Myq/5IZniMp+ZJurmRDeOoRDe4URYN7u5/Zhcyv2q1gGzGku9nTo+zyWE+xeMcTOAYQ8=\n";

  @Test
  void parsesSpecExample() {
    Checkpoint cp = Checkpoint.parse(EXAMPLE);
    assertEquals("example.com/behind-the-sofa", cp.origin());
    assertEquals(20852163L, cp.treeSize());
    assertArrayEquals(
        Base64.getDecoder().decode("CsUYapGGPo4dkMgIAUqom/Xajj7h2fB2MPA3j2jxq2I="), cp.rootHash());
    assertEquals(1, cp.signatures().size());
    assertEquals(4, cp.signatures().get(0).keyHash4().length);
    assertEquals(64, cp.signatures().get(0).signature().length);
    assertEquals(EXAMPLE, cp.rawNote());
  }

  @Test
  void keepsExtensionLinesOutOfTheHeadAndAllSignatures() {
    Checkpoint cp = Checkpoint.parse(Fixtures.checkpoint());
    assertEquals(1945694849L, cp.treeSize());
    assertEquals(4, cp.signatures().size());
  }

  @Test
  void rejectsMalformedNotes() {
    assertReason(Reason.FORMAT, EXAMPLE.substring(0, EXAMPLE.length() - 1));
    assertReason(Reason.FORMAT, EXAMPLE.replace("\n\n", "\n"));
    assertReason(Reason.FORMAT, EXAMPLE.replace("20852163\n", "20852163\n\n"));
    assertReason(Reason.TREE_SIZE, EXAMPLE.replace("20852163", "020852163"));
    assertReason(Reason.TREE_SIZE, EXAMPLE.replace("20852163", "-1"));
    assertReason(Reason.TREE_SIZE, EXAMPLE.replace("20852163", "99999999999999999999"));
    assertReason(Reason.ROOT_HASH, EXAMPLE.replace("q2I=", "q2J="));
    assertReason(
        Reason.ROOT_HASH, EXAMPLE.replace("CsUYapGGPo4dkMgIAUqom/Xajj7h2fB2MPA3j2jxq2I=", "AAAA"));
    assertReason(Reason.SIGNATURE, EXAMPLE.replace("\u2014 ", "- "));
    assertReason(Reason.SIGNATURE, EXAMPLE.replace("behind-the-sofa Az3", "behind+sofa Az3"));
    assertReason(Reason.FORMAT, EXAMPLE.replace("20852163", "2085\t2163"));
  }

  private static void assertReason(Reason expected, String note) {
    MalformedCheckpointException e =
        assertThrows(MalformedCheckpointException.class, () -> Checkpoint.parse(note));
    assertEquals(expected, e.reason(), e.getMessage());
  }
}
