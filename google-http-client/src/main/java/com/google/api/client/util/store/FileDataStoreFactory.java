/*
 * Copyright (c) 2013 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.google.api.client.util.store;

import com.google.api.client.util.IOUtils;
import com.google.api.client.util.Maps;
import com.google.common.base.StandardSystemProperty;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Serializable;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileOwnerAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Thread-safe file implementation of a credential store.
 *
 * <p>For security purposes, the file's permissions are set such that the file is only accessible by
 * the file's owner.
 *
 * <p>Note: this class is not compatible with Android lower than API level 26 (Oreo). For an
 * implementation compatible with Android < 26, please use
 * com.google.api.client.extensions.android.util.store.FileDataStoreFactory which is provided by
 * com.google.http-client:google-http-client-android.
 *
 * @since 1.16
 * @author Yaniv Inbar
 */
public class FileDataStoreFactory extends AbstractDataStoreFactory {

  private static final boolean IS_WINDOWS;

  static {
    try {
      IS_WINDOWS =
          StandardSystemProperty.OS_NAME.value().toLowerCase(Locale.ENGLISH).startsWith("windows");
    } catch (Throwable ex) {
      Logger.getLogger(FileDataStoreFactory.class.getName()).severe(ex.getMessage());
      throw ex;
    }
  }

  /** Owner-only directory permissions ({@code rwx------}, mode {@code 0700}). */
  private static final Set<PosixFilePermission> OWNER_DIR_PERMISSIONS =
      EnumSet.of(
          PosixFilePermission.OWNER_READ,
          PosixFilePermission.OWNER_WRITE,
          PosixFilePermission.OWNER_EXECUTE);

  /** Owner-only file permissions ({@code rw-------}, mode {@code 0600}). */
  private static final Set<PosixFilePermission> OWNER_FILE_PERMISSIONS =
      EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

  /** Directory to store data. */
  private final File dataDirectory;

  /** @param dataDirectory data directory */
  public FileDataStoreFactory(File dataDirectory) throws IOException {
    dataDirectory = dataDirectory.getCanonicalFile();
    // error if it is a symbolic link
    if (IOUtils.isSymbolicLink(dataDirectory)) {
      throw new IOException("unable to use a symbolic link: " + dataDirectory);
    }
    // Use Paths.get(getAbsolutePath()) instead of File.toPath() because Android API 19 Animal
    // Sniffer checks ignore java.nio.file.* references but fail on File.toPath().
    Path dirPath = Paths.get(dataDirectory.getAbsolutePath());
    // On POSIX filesystems, create missing directories atomically with 0700 permissions so they
    // never briefly exist with broader default umask permissions. Skip POSIX attributes on Windows
    // (where NTFS ACLs are applied below instead of POSIX mode bits) and on non-POSIX filesystems
    // (where passing PosixFilePermissions throws UnsupportedOperationException).
    if (isPosix(dirPath)) {
      Files.createDirectories(dirPath, PosixFilePermissions.asFileAttribute(OWNER_DIR_PERMISSIONS));
    } else if (!dataDirectory.exists() && !dataDirectory.mkdirs()) {
      throw new IOException("unable to create directory: " + dataDirectory);
    }
    this.dataDirectory = dataDirectory;

    // Always tighten permissions on dataDirectory after creation: Files.createDirectories does not
    // modify permissions on pre-existing directories, and Windows requires setting an explicit
    // owner-only NTFS ACL.
    if (IS_WINDOWS) {
      setPermissionsToOwnerOnlyWindows(dataDirectory);
    } else {
      setPermissionsToOwnerOnly(dataDirectory);
    }
  }

  /** Returns the data directory. */
  public final File getDataDirectory() {
    return dataDirectory;
  }

  @Override
  protected <V extends Serializable> DataStore<V> createDataStore(String id) throws IOException {
    return new FileDataStore<V>(this, dataDirectory, id);
  }

  /**
   * File data store that inherits from the abstract memory data store because the key-value pairs
   * are stored in a memory cache, and saved in the file (see {@link #save()} when changing values.
   *
   * @param <V> serializable type of the mapped value
   */
  static class FileDataStore<V extends Serializable> extends AbstractMemoryDataStore<V> {

    /** File to store data. */
    private final File dataFile;

    FileDataStore(FileDataStoreFactory dataStore, File dataDirectory, String id)
        throws IOException {
      super(dataStore, id);
      this.dataFile = new File(dataDirectory, id);
      // error if it is a symbolic link
      if (IOUtils.isSymbolicLink(dataFile)) {
        throw new IOException("unable to use a symbolic link: " + dataFile);
      }
      // Use Paths.get(getAbsolutePath()) instead of File.toPath() for Android API 19 Animal
      // Sniffer compatibility.
      Path dataPath = Paths.get(dataFile.getAbsolutePath());
      if (createDataFile(dataPath)) {
        keyValueMap = Maps.newHashMap();
        // save the credentials to create a new file
        save();
      } else {
        validateExistingDataFile(dataPath);
        // On POSIX filesystems, restrict pre-existing data files (for example, created by earlier
        // versions with default umask permissions) to 0600 before reading them. Windows skips this
        // because POSIX mode bits do not apply and files inside dataDirectory inherit its
        // owner-only NTFS ACL.
        if (isPosix(dataPath)) {
          setFilePermissionsToOwnerOnly(dataPath);
        }
        // load credentials from existing file
        keyValueMap = IOUtils.deserialize(new FileInputStream(dataFile));
      }
    }

    /**
     * Validates that an existing data file path is a regular file and not a symbolic link before
     * modifying permissions, reading, or writing. Rejecting non-regular files up front prevents
     * stripping the execute bit from a pre-existing subdirectory whose name matches the store ID.
     */
    private void validateExistingDataFile(Path dataPath) throws IOException {
      // Re-check symbolic links (including broken symlinks via Files.isSymbolicLink).
      if (IOUtils.isSymbolicLink(dataFile) || Files.isSymbolicLink(dataPath)) {
        throw new IOException("unable to use a symbolic link: " + dataFile);
      }
      if (!Files.isRegularFile(dataPath, LinkOption.NOFOLLOW_LINKS)) {
        throw new IOException("unable to use a non-regular file: " + dataFile);
      }
    }

    /**
     * Creates the data file if it does not already exist.
     *
     * <p>On POSIX filesystems, passes {@link #OWNER_FILE_PERMISSIONS} to {@link Files#createFile}
     * so new files are created atomically with mode {@code 0600} instead of inheriting the default
     * umask. On Windows and other non-POSIX filesystems (where POSIX file attributes are
     * unsupported), falls back to {@link File#createNewFile()}. On Windows, new files inherit the
     * owner-only NTFS ACL set on {@code dataDirectory}.
     *
     * @return {@code true} if a new file was created, or {@code false} if the path already existed
     */
    private static boolean createDataFile(Path dataPath) throws IOException {
      if (isPosix(dataPath)) {
        try {
          Files.createFile(dataPath, PosixFilePermissions.asFileAttribute(OWNER_FILE_PERMISSIONS));
          return true;
        } catch (FileAlreadyExistsException e) {
          // Path already exists (including symlinks). Let the caller validate it.
          return false;
        }
      }
      return dataPath.toFile().createNewFile();
    }

    /**
     * Opens an existing data file for overwriting without creating a new file.
     *
     * <p>Omitting {@link StandardOpenOption#CREATE} ensures {@link #save()} never silently creates
     * a missing file with default umask permissions. On POSIX filesystems, {@link
     * LinkOption#NOFOLLOW_LINKS} ensures the open fails if the path was replaced with a symbolic
     * link; it is omitted on Windows and other non-POSIX filesystems where it is unsupported.
     */
    private static OutputStream openForWrite(Path dataPath) throws IOException {
      if (isPosix(dataPath)) {
        return Files.newOutputStream(
            dataPath,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
            LinkOption.NOFOLLOW_LINKS);
      }
      return Files.newOutputStream(
          dataPath, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    @Override
    public void save() throws IOException {
      // Use Paths.get(getAbsolutePath()) instead of File.toPath() for Android API 19 Animal
      // Sniffer compatibility.
      Path dataPath = Paths.get(dataFile.getAbsolutePath());
      if (IOUtils.isSymbolicLink(dataFile) || Files.isSymbolicLink(dataPath)) {
        throw new IOException("unable to use a symbolic link: " + dataFile);
      }
      // Recreate the file atomically with owner-only permissions if it was removed externally, or
      // validate that the existing path is still a regular file before overwriting it.
      if (!createDataFile(dataPath)) {
        validateExistingDataFile(dataPath);
      }
      // IOUtils.serialize closes the output stream in a finally block.
      IOUtils.serialize(keyValueMap, openForWrite(dataPath));
    }

    @Override
    public FileDataStoreFactory getDataStoreFactory() {
      return (FileDataStoreFactory) super.getDataStoreFactory();
    }
  }

  /**
   * Returns whether POSIX file permissions should be used for {@code path}. Returns {@code false}
   * on Windows (which configures NTFS ACLs via {@link #setPermissionsToOwnerOnlyWindows}) and on
   * non-POSIX filesystems (where POSIX attributes throw {@link UnsupportedOperationException}).
   */
  private static boolean isPosix(Path path) {
    return !IS_WINDOWS && path.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  /**
   * Attempts to set the given directory's permissions such that it can only be read, written, and
   * executed by the directory's owner.
   *
   * @param file the directory's permissions to modify
   * @throws IOException if the permissions can't be set
   */
  private static void setPermissionsToOwnerOnly(File file) throws IOException {
    try {
      Files.setPosixFilePermissions(Paths.get(file.getAbsolutePath()), OWNER_DIR_PERMISSIONS);
    } catch (RuntimeException exception) {
      throw new IOException("Unable to set permissions for " + file, exception);
    }
  }

  /**
   * Attempts to set the given data file's POSIX permissions to owner-only read/write ({@code
   * rw-------}).
   *
   * @param path the data file whose permissions to modify
   * @throws IOException if the permissions can't be set
   */
  private static void setFilePermissionsToOwnerOnly(Path path) throws IOException {
    try {
      Files.setPosixFilePermissions(path, OWNER_FILE_PERMISSIONS);
    } catch (RuntimeException exception) {
      // Wrap UnsupportedOperationException or SecurityException into IOException to match
      // setPermissionsToOwnerOnly.
      throw new IOException("Unable to set permissions for " + path, exception);
    }
  }

  private static void setPermissionsToOwnerOnlyWindows(File file) throws IOException {
    Path path = Paths.get(file.getAbsolutePath());
    FileOwnerAttributeView fileAttributeView =
        Files.getFileAttributeView(path, FileOwnerAttributeView.class);
    UserPrincipal owner = fileAttributeView.getOwner();

    // get view
    AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);

    // All available entries
    Set<AclEntryPermission> permissions =
        ImmutableSet.of(
            AclEntryPermission.APPEND_DATA,
            AclEntryPermission.DELETE,
            AclEntryPermission.DELETE_CHILD,
            AclEntryPermission.READ_ACL,
            AclEntryPermission.READ_ATTRIBUTES,
            AclEntryPermission.READ_DATA,
            AclEntryPermission.READ_NAMED_ATTRS,
            AclEntryPermission.SYNCHRONIZE,
            AclEntryPermission.WRITE_ACL,
            AclEntryPermission.WRITE_ATTRIBUTES,
            AclEntryPermission.WRITE_DATA,
            AclEntryPermission.WRITE_NAMED_ATTRS,
            AclEntryPermission.WRITE_OWNER);

    // create ACL to give owner everything
    AclEntry entry =
        AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(owner)
            .setPermissions(permissions)
            .build();

    // Overwrite the ACL with only this permission
    try {
      view.setAcl(ImmutableList.of(entry));
    } catch (SecurityException ex) {
      throw new IOException("Unable to set permissions for " + file, ex);
    }
  }
}
