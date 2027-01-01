package firstcert.ct;

import java.time.Instant;

/** A checkpoint that the log has signed. Only {@link CheckpointVerifier} makes these. */
public final class VerifiedCheckpoint {
  private final Checkpoint checkpoint;
  private final Instant signedAt;

  VerifiedCheckpoint(Checkpoint checkpoint, Instant signedAt) {
    this.checkpoint = checkpoint;
    this.signedAt = signedAt;
  }

  public long treeSize() {
    return checkpoint.treeSize();
  }

  /** The Merkle root of the first {@link #treeSize} entries. */
  public byte[] rootHash() {
    return checkpoint.rootHash().clone();
  }

  /** The time in the log's signature. */
  public Instant signedAt() {
    return signedAt;
  }

  /** The whole note as the log sent it. */
  public String rawNote() {
    return checkpoint.rawNote();
  }

  @Override
  public String toString() {
    return checkpoint.origin() + " size " + treeSize() + " signed at " + signedAt;
  }
}
