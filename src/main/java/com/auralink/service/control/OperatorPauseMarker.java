package com.auralink.service.control;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.Arrays;
import java.util.Set;

/** Reads a fixed operator marker in an existing private runtime directory. */
public final class OperatorPauseMarker {

   public enum State { AVAILABLE, PAUSED, UNAVAILABLE }

   private static final Set<PosixFilePermission> DIRECTORY = PosixFilePermissions.fromString("rwx------");
   private static final Set<PosixFilePermission> FILE = PosixFilePermissions.fromString("rw-------");

   private final Path root;
   private final Path marker;
   private final byte[] expectedContent;
   private final Object rootKey;
   private final UserPrincipal owner;

   public OperatorPauseMarker(Path root, String markerName, String markerContent) {
      this.root = root.toAbsolutePath().normalize();
      marker = this.root.resolve(requireBasename(markerName));
      expectedContent = markerContent.getBytes(StandardCharsets.US_ASCII);
      try {
         var attributes = attributes(this.root);
         rootKey = attributes.fileKey();
         owner = attributes.owner();
      } catch (IOException unavailable) {
         throw new IllegalArgumentException("Operator control root is unavailable", unavailable);
      }
   }

   public State state() {
      try {
         if (!hasExpectedRoot()) {
            return State.UNAVAILABLE;
         }

         PosixFileAttributes before;
         try {
            before = attributes(marker);
         } catch (NoSuchFileException absent) {
            return hasExpectedRoot() ? State.AVAILABLE : State.UNAVAILABLE;
         }
         if (!isPrivateMarker(before)) {
            return State.UNAVAILABLE;
         }

         byte[] content;
         try (var input = Files.newInputStream(marker, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            content = input.readNBytes(expectedContent.length + 1);
         }
         var after = attributes(marker);
         if (Arrays.equals(expectedContent, content) && before.fileKey().equals(after.fileKey())
             && before.lastModifiedTime().equals(after.lastModifiedTime()) && isPrivateMarker(after)
             && hasExpectedRoot()) {
            return State.PAUSED;
         }
      } catch (IOException | RuntimeException refused) {
         return State.UNAVAILABLE;
      }
      return State.UNAVAILABLE;
   }

   private boolean hasExpectedRoot() throws IOException {
      for (Path ancestor = root; ancestor != null; ancestor = ancestor.getParent()) {
         if (Files.isSymbolicLink(ancestor)) {
            return false;
         }
      }
      var directory = attributes(root);
      return directory.isDirectory() && rootKey != null && rootKey.equals(directory.fileKey())
         && owner.equals(directory.owner()) && DIRECTORY.equals(directory.permissions());
   }

   private boolean isPrivateMarker(PosixFileAttributes file) throws IOException {
      return file.isRegularFile() && file.fileKey() != null && file.size() == expectedContent.length
         && owner.equals(file.owner()) && FILE.equals(file.permissions())
         && Integer.valueOf(1).equals(Files.getAttribute(marker, "unix:nlink", LinkOption.NOFOLLOW_LINKS));
   }

   private static PosixFileAttributes attributes(Path path) throws IOException {
      return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
   }

   private static Path requireBasename(String name) {
      if (name == null || name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('\\') >= 0) {
         throw new IllegalArgumentException("Operator marker must be a basename");
      }
      Path path = Path.of(name);
      if (path.isAbsolute() || path.getNameCount() != 1 || !name.equals(path.toString())) {
         throw new IllegalArgumentException("Operator marker must be a basename");
      }
      return path;
   }
}
