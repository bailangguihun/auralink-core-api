package com.auralink.service.control;

import static com.auralink.service.control.OperatorPauseMarker.State.AVAILABLE;
import static com.auralink.service.control.OperatorPauseMarker.State.PAUSED;
import static com.auralink.service.control.OperatorPauseMarker.State.UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OperatorPauseMarkerTest {

   private static final String NAME = ".fixture-suspended-v1";
   private static final String CONTENT = "Fixture submissions suspended v1\n";

   @TempDir
   Path directory;
   private Path root;
   private Path marker;

   @BeforeEach
   void prepareRoot() throws IOException {
      root = Files.createDirectory(directory.resolve("private"),
         PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      marker = root.resolve(NAME);
   }

   @Test
   void observesOnlyTheConfiguredMarkerAndResumesOnRemoval() throws IOException {
      var control = new OperatorPauseMarker(root, NAME, CONTENT);
      writePrivateFile(root.resolve(".other-suspended-v1"), CONTENT);
      assertEquals(AVAILABLE, control.state());

      writePrivateFile(marker, CONTENT);
      assertEquals(PAUSED, control.state());
      assertEquals(PAUSED, new OperatorPauseMarker(root, NAME, CONTENT).state());

      Files.delete(marker);
      assertEquals(AVAILABLE, control.state());
   }

   @Test
   void rejectsMarkerPathsOutsideTheDirectChildNamespace() {
      for (String name : new String[]{"", ".", "..", "../escape", "sub/file", "sub/", "/tmp/file", "sub\\file"}) {
         assertThrows(IllegalArgumentException.class, () -> new OperatorPauseMarker(root, name, CONTENT), name);
      }
   }

   @Test
   void rejectsWrongBytesInsecurePermissionsAndLinks() throws IOException {
      var control = new OperatorPauseMarker(root, NAME, CONTENT);
      writePrivateFile(marker, "X" + CONTENT.substring(1));
      assertEquals(UNAVAILABLE, control.state());

      Files.writeString(marker, CONTENT);
      Files.setPosixFilePermissions(marker, PosixFilePermissions.fromString("rw-r--r--"));
      assertEquals(UNAVAILABLE, control.state());
      Files.delete(marker);

      Path other = root.resolve("other");
      writePrivateFile(other, CONTENT);
      Files.createSymbolicLink(marker, other);
      assertEquals(UNAVAILABLE, control.state());
      Files.delete(marker);

      Files.createLink(marker, other);
      assertEquals(UNAVAILABLE, control.state());
   }

   @Test
   void rejectsUnsafeOrReplacedRootEvenIfMarkerIsAbsent() throws IOException {
      var control = new OperatorPauseMarker(root, NAME, CONTENT);
      Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
      assertEquals(UNAVAILABLE, control.state());

      Files.move(root, directory.resolve("original"));
      Files.createDirectory(root,
         PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      assertEquals(UNAVAILABLE, control.state());
   }

   private static void writePrivateFile(Path path, String content) throws IOException {
      Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
      Files.writeString(path, content);
   }
}
