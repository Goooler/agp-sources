/*
 * Copyright (C) 2015 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.utils

import com.google.common.base.Optional
import com.google.common.collect.FluentIterable
import com.google.common.hash.HashCode
import com.google.common.io.Files.asCharSink
import com.google.common.io.Files.createParentDirs
import com.google.common.io.Files.fileTraverser
import com.google.common.io.Files.getNameWithoutExtension
import com.google.common.io.Files.isFile
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.Objects
import java.util.function.Predicate
import java.util.regex.Pattern

object FileUtils {
  private val UNSAFE_FILENAME_CHARS = Regex("[:\\\\/*\"?|<>']")

  /**
   * Recursively deletes a path.
   *
   * @param path the path delete, may exist or not
   * @throws IOException failed to delete the file / directory
   */
  @JvmStatic
  @Throws(IOException::class)
  fun deletePath(path: File) {
    deleteRecursivelyIfExists(path)
  }

  /**
   * Recursively deletes a directory content (including the sub directories) but not itself.
   *
   * @param directory the directory, that must exist and be a valid directory
   * @throws IOException failed to delete the file / directory
   */
  @JvmStatic
  @Throws(IOException::class)
  fun deleteDirectoryContents(directory: File) {
    require(directory.isDirectory) { "!directory.isDirectory" }

    val files = directory.listFiles()!!
    for (file in files) {
      deletePath(file)
    }
  }

  /**
   * Makes sure [path] is an empty directory. If [path] is a directory, its contents are removed recursively, leaving an empty directory. If
   * [path] is not a directory, it is removed and a directory created with the given path. If [path] does not exist, a directory is created
   * with the given path.
   *
   * @param path the path, that may exist or not and may be a file or directory
   * @throws IOException failed to delete directory contents, failed to delete [path] or failed to create a directory at [path]
   */
  @JvmStatic
  @Throws(IOException::class)
  fun cleanOutputDir(path: File) {
    if (!path.isDirectory) {
      if (path.exists()) {
        deletePath(path)
      }

      if (!path.mkdirs()) {
        throw IOException("Could not create empty folder $path")
      }

      return
    }

    deleteDirectoryContents(path)
  }

  /**
   * Copies a regular file from one path to another, preserving file attributes. If the destination file exists, it gets overwritten. If the
   * [from] file is read-only on windows, the [to] file will be left read-write so that it can be overwritten the next time this function is
   * called.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun copyFile(from: File, to: File) {
    copyFile(from.toPath(), to.toPath())
  }

  /**
   * Copies a regular file from one path to another. This function uses two standard copy options:
   * - COPY_ATTRIBUTES copies platform-dependent attributes like file timestamp (only used for non-Windows OSes because performance is worse
   *   for Windows and better for non-Windows OSes).
   * - REPLACE_EXISTING will try to delete the target file before the copy. If you want other options, there is an overload which lets you
   *   set a custom set.
   *
   * Lastly, if the [from] file is read-only on windows, the [to] file will be left read-write so that it can be overwritten the next time
   * this function is called.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun copyFile(from: Path, to: Path) {
    if (System.getProperty("os.name").lowercase(Locale.US).contains("windows")) {
      copyFile(from, to, StandardCopyOption.REPLACE_EXISTING)
    } else {
      copyFile(from, to, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING)
    }
  }

  /**
   * Copies a regular file from one path to another. If the [from] file is read-only on windows, the [to] file will be left read-write so
   * that it can be overwritten the next time this function is called.
   */
  // Suppress because this is the sanctioned use of Files.copy.
  // See https://issuetracker.google.com/182063560
  @JvmStatic
  @Throws(IOException::class)
  @Suppress("NoNioFilesCopy")
  fun copyFile(from: Path, to: Path, vararg options: CopyOption) {
    Files.copy(from, to, *options)
    /*
     * Some source-control systems on Windows use the read-only bit to signify that the
     * file has not been checked out. If we're copying one of these files then we don't
     * want to propagate that bit because a followup call to [copyFile] would not be
     * able to overwrite the file a second time.
     */
    setWritable(to)
  }

  /**
   * Set the destination file to writeable.
   *
   * Special note: JimFS doesn't support converting to File from Path and Path doesn't support checking or setting the Windows readonly bit.
   * We have to catch this case and skip the setting writable=true.
   */
  private fun setWritable(path: Path) {
    val fileOrNull =
      try {
        path.toFile()
      } catch (_: UnsupportedOperationException) {
        null
      }
    if (fileOrNull != null && !fileOrNull.canWrite()) {
      fileOrNull.setWritable(true)
    }
  }

  /**
   * Copies a directory from one path to another. If the destination directory exists, the file contents are merged and files from the
   * source directory overwrite files in the destination.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun copyDirectory(from: File, to: File) {
    copyDirectory(from.toPath(), to.toPath(), true)
  }

  /**
   * Copies a directory from one path to another. If the destination directory exists, the file contents are merged and files from the
   * source directory overwrite files in the destination. The [copyDotFiles] parameter determines whether the files and directories with
   * names starting with '.' are copied or not.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun copyDirectory(from: Path, to: Path, copyDotFiles: Boolean) {
    copyDirectory(from, to) { path -> copyDotFiles || !path.fileName.toString().startsWith(".") }
  }

  /**
   * Copies a directory from one path to another. If the destination directory exists, the file contents are merged and files from the
   * source directory overwrite files in the destination.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun copyDirectory(from: Path, to: Path, filter: Predicate<Path>) {
    require(Files.isDirectory(from)) { "\"${from.toAbsolutePath()}\" is not a directory." }
    require(Files.notExists(to, NOFOLLOW_LINKS) || Files.isDirectory(to, NOFOLLOW_LINKS)) {
      "\"${from.toAbsolutePath()}\" exists and is not a directory."
    }
    require(!isAncestor(from, to, false)) { "\"${from.toAbsolutePath()}\" is ancestor of \"$to\". Can't copy to itself" }

    Files.walkFileTree(
      from,
      object : SimpleFileVisitor<Path>() {
        @Throws(IOException::class)
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
          if (dir != from && !filter.test(dir)) {
            return FileVisitResult.SKIP_SUBTREE
          }
          Files.createDirectories(sourceToTarget(dir))
          return FileVisitResult.CONTINUE
        }

        @Throws(IOException::class)
        override fun visitFile(sourceFile: Path, attrs: BasicFileAttributes): FileVisitResult {
          if (filter.test(sourceFile)) {
            copyFile(sourceFile, sourceToTarget(sourceFile))
          }
          return FileVisitResult.CONTINUE
        }

        private fun sourceToTarget(sourceFile: Path): Path {
          return to.resolve(from.relativize(sourceFile).toString())
        }
      },
    )
  }

  /**
   * Checks if [p1] is an ancestor of [p2].
   *
   * @param p1 supposed ancestor
   * @param p2 supposed descendant
   * @param strict if p1 and p2 is the same path, the method returns `!strict`
   * @return true if [p1] is parent of [p2], false otherwise
   */
  private fun isAncestor(p1: Path, p2: Path, strict: Boolean): Boolean {
    val relative =
      try {
        realPath(p1).relativize(realPath(p2))
      } catch (_: IllegalArgumentException) {
        return false
      }
    if (relative.nameCount == 0) {
      return !strict
    }
    return relative.getName(0).toString() != ".."
  }

  /** Returns `path.toRealPath()` or the original [path] in case of IO errors. */
  @JvmStatic
  fun realPath(path: Path): Path {
    return try {
      path.toRealPath()
    } catch (_: IOException) {
      path
    }
  }

  /** Makes a copy of the given file in the specified directory, preserving the name and file attributes. */
  @JvmStatic
  @Throws(IOException::class)
  fun copyFileToDirectory(from: File, to: File) {
    copyFile(from, File(to, from.name))
  }

  /**
   * Makes a copy of the given directory in the specified destination directory.
   *
   * @see copyDirectory
   */
  @JvmStatic
  @Throws(IOException::class)
  fun copyDirectoryToDirectory(from: File, to: File) {
    copyDirectory(from, File(to, from.name))
  }

  /**
   * Makes a copy of the directory's content, in the specified location, while maintaining the directory structure. So the entire directory
   * tree from the source will be copied.
   *
   * @param from directory from which the content is copied
   * @param to destination directory, will be created if does not exist
   */
  @JvmStatic
  @Throws(IOException::class)
  fun copyDirectoryContentToDirectory(from: File, to: File) {
    require(from.isDirectory) { "Source path is not a directory." }

    val children = from.listFiles() ?: return
    for (f in children) {
      if (f.isDirectory) {
        val destination = File(to, f.toRelativeString(from))
        createParentDirs(destination)
        mkdirs(destination)

        copyDirectoryContentToDirectory(f, destination)
      } else if (f.isFile) {
        val destination = File(to, f.parentFile.toRelativeString(from))
        createParentDirs(destination)
        mkdirs(destination)

        copyFileToDirectory(f, destination)
      }
    }
  }

  /**
   * Creates a directory, if it doesn't exist.
   *
   * @param folder the directory to create, may already exist
   * @return [folder]
   */
  @JvmStatic
  fun mkdirs(folder: File): File {
    // Attempt to create first.
    // If failure only throw if folder does not exist.
    // This makes this method able to create the same folder(s) from different thread.
    if (!folder.mkdirs() && !folder.isDirectory) {
      throw RuntimeException("Cannot create directory $folder")
    }

    return folder
  }

  /**
   * Deletes an existing file or an existing empty directory.
   *
   * @param file the file or directory to delete. The file/directory must exist, if the directory exists, it must be empty.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun delete(file: File) {
    Files.delete(file.toPath())
  }

  /**
   * Deletes a file or an empty directory if it exists.
   *
   * @param file the file or directory to delete. The file/directory may not exist; if the directory exists, it must be empty.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun deleteIfExists(file: File) {
    Files.deleteIfExists(file.toPath())
  }

  /**
   * Deletes a file or a directory if it exists. If the directory is not empty, its contents will be deleted recursively.
   *
   * @param file the file or directory to delete. The file/directory may not exist; if the directory exists, it may be non-empty.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun deleteRecursivelyIfExists(file: File) {
    PathUtils.deleteRecursivelyIfExists(file.toPath())
  }

  @JvmStatic
  @Throws(IOException::class)
  fun renameTo(file: File, to: File) {
    if (!file.renameTo(to)) {
      throw IOException("Failed to rename ${file.absolutePath} to $to")
    }
  }

  /**
   * Joins a list of path segments to a given File object.
   *
   * @param dir the file object.
   * @param paths the segments.
   * @return a new File object.
   */
  @JvmStatic
  fun join(dir: File, vararg paths: String): File {
    if (paths.isEmpty()) {
      return dir
    }

    return File(dir, paths.joinToString(File.separator) { Objects.requireNonNull(it) })
  }

  /**
   * Joins a list of path segments to a given File object.
   *
   * @param dir the file object.
   * @param paths the segments.
   * @return a new File object.
   */
  @JvmStatic
  fun join(dir: File, paths: Iterable<String>): File {
    return File(dir, paths.filter { it.isNotEmpty() }.joinToString(File.separator))
  }

  /**
   * Joins a set of segment into a string, separating each segments with a host-specific path separator.
   *
   * @param paths the segments.
   * @return a string with the segments.
   */
  @JvmStatic
  fun join(vararg paths: String): String {
    return paths.filter { it.isNotEmpty() }.joinToString(File.separator)
  }

  /**
   * Joins a set of segment into a string, separating each segments with a host-specific path separator.
   *
   * @param paths the segments.
   * @return a string with the segments.
   */
  @JvmStatic
  fun join(paths: Iterable<String>): String {
    return paths.joinToString(File.separator) { Objects.requireNonNull(it) }
  }

  /** Loads a text file forcing the line separator to be of Unix style '\n' rather than being Windows style '\r\n'. */
  @JvmStatic
  @Throws(IOException::class)
  fun loadFileWithUnixLineSeparators(file: File): String {
    return Files.readAllLines(file.toPath()).joinToString("\n")
  }

  /**
   * Converts a /-based path into a path using the system dependent separator.
   *
   * @param path the system independent path to convert
   * @return the system dependent path
   */
  @JvmStatic
  fun toSystemDependentPath(path: String): String {
    return if (File.separatorChar != '/') path.replace('/', File.separatorChar) else path
  }

  /**
   * Escapes all OS dependent chars if necessary.
   *
   * @param path the file path to escape.
   * @return the escaped file path or itself if it is not necessary.
   */
  @JvmStatic
  fun escapeSystemDependentCharsIfNecessary(path: String): String {
    return if (File.separatorChar == '\\') path.replace("\\", "\\\\") else path
  }

  /**
   * Converts a system-dependent path into a /-based path.
   *
   * @param path the system dependent path
   * @return the system independent path
   */
  @JvmStatic
  fun toSystemIndependentPath(path: String): String {
    return if (File.separatorChar != '/') path.replace(File.separatorChar, '/') else path
  }

  /**
   * Returns an absolute path that can be open by system APIs for all platforms.
   *
   * @param file The file whose path needs to be converted.
   * @return On non-Windows platforms, the absolute path of the file. On Windows, the absolute path preceded by "\\?\". This ensures that
   *   Windows API calls can open the path even if it is more than 260 characters long.
   */
  @JvmStatic
  fun toExportableSystemDependentPath(file: File): String {
    if (File.separatorChar != '/' && !file.absolutePath.startsWith("\\\\?\\")) {
      return "\\\\?\\" + file.absolutePath
    }
    return file.absolutePath
  }

  @JvmStatic
  @Throws(IOException::class)
  fun sha1(file: File): String {
    return sha1(Files.readAllBytes(file.toPath()))
  }

  private fun sha1(bytes: ByteArray): String {
    return HashCode.fromBytes(MessageDigest.getInstance("SHA-1").digest(bytes)).toString()
  }

  @JvmStatic
  fun getAllFiles(dir: File): FluentIterable<File> {
    return FluentIterable.from(fileTraverser().depthFirstPreOrder(dir)).filter(isFile())
  }

  @JvmStatic
  fun getNamesAsCommaSeparatedList(files: Iterable<File>): String {
    return files.joinToString(", ") { it.name }
  }

  /**
   * Replace all unsafe characters for a file name (OS independent) with an underscore
   *
   * @param input a potentially unsafe file name
   * @return a safe file name
   */
  @JvmStatic
  fun sanitizeFileName(input: String): String {
    return input.replace(UNSAFE_FILENAME_CHARS, "_")
  }

  /** Chooses a directory name, based on a JAR file name, considering exploded-aar and classes.jar. */
  @JvmStatic
  fun getDirectoryNameForJar(inputFile: File): String {
    // add a hash of the original file path.
    val hashCode = sha1(inputFile.absolutePath.toByteArray(StandardCharsets.UTF_16LE))

    var name = getNameWithoutExtension(inputFile.name)
    if (name == "classes" && inputFile.absolutePath.contains("exploded-aar")) {
      // This naming scheme is coming from DependencyManager#computeArtifactPath.
      val versionDir = inputFile.parentFile.parentFile
      val artifactDir = versionDir.parentFile
      val groupDir = artifactDir.parentFile

      name = "${groupDir.name}-${artifactDir.name}-${versionDir.name}"
    }
    return "${name}_$hashCode"
  }

  /**
   * Creates a new text file with the given content. The file should not exist when this method is called.
   *
   * @param file the file to write to
   * @param content the new content of the file
   */
  @JvmStatic
  @Throws(IOException::class)
  fun createFile(file: File, content: String) {
    require(!file.exists()) { "$file exists already." }

    writeToFile(file, content)
  }

  /**
   * Creates a new text file or replaces content of an existing file.
   *
   * @param file the file to write to
   * @param content the new content of the file
   */
  @JvmStatic
  @Throws(IOException::class)
  fun writeToFile(file: File, content: String) {
    createParentDirs(file)
    asCharSink(file, StandardCharsets.UTF_8).write(content)
  }

  /**
   * Writes to [file] atomically by invoking [writer] on a temporary sibling file and then moving it into place.
   *
   * If [file] already exists and is not writable, throws [AccessDeniedException]. If [writer] or the move fails, the temporary file is
   * deleted before rethrowing the exception.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun writeFileAtomically(file: Path, writer: (Path) -> Unit) {
    if (Files.exists(file) && !Files.isWritable(file)) {
      throw AccessDeniedException(file.toString())
    }
    val parent = file.toAbsolutePath().parent
    val tempFile = Files.createTempFile(parent, ".tmp", ".tmp")
    try {
      writer(tempFile)
      try {
        Files.move(tempFile, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      } catch (_: AtomicMoveNotSupportedException) {
        Files.move(tempFile, file, StandardCopyOption.REPLACE_EXISTING)
      }
    } catch (t: Throwable) {
      try {
        Files.deleteIfExists(tempFile)
      } catch (e: IOException) {
        t.addSuppressed(e)
      }
      throw t
    }
  }

  /** Find a list of files in a directory, using a specified path pattern. */
  @JvmStatic
  fun find(base: File, pattern: Pattern): List<File> {
    require(base.isDirectory) { "'${base.absolutePath}' must be a directory." }
    return fileTraverser().depthFirstPreOrder(base).filter { file ->
      pattern.matcher(toSystemIndependentPath(file.path)).find()
    }
  }

  /** Find a file with the specified name in a given directory. */
  @JvmStatic
  fun find(base: File, name: String): Optional<File> {
    require(base.isDirectory) { "'${base.absolutePath}' must be a directory." }
    return Optional.fromNullable(fileTraverser().depthFirstPreOrder(base).lastOrNull { file -> name == file.name })
  }

  /** Join multiple file paths as String. */
  @JvmStatic
  fun joinFilePaths(files: Iterable<File>): String {
    return files.joinToString(File.pathSeparator) { it.absolutePath }
  }

  /**
   * Returns `true` if the parent directory of the given file/directory exists, and `false` otherwise. Note that this method resolves the
   * real path of the given file/directory first via [File.getCanonicalFile].
   */
  @JvmStatic
  fun parentDirExists(file: File): Boolean {
    val canonicalFile =
      try {
        file.canonicalFile
      } catch (e: IOException) {
        throw UncheckedIOException(e)
      }

    return canonicalFile.parentFile != null && canonicalFile.parentFile.exists()
  }

  /**
   * Returns `true` if a file/directory is located directly or indirectly inside a base directory.
   *
   * The given file/directories may or may not exist.
   *
   * Note on corner cases:
   * - Case sensitivity: Internally, this method uses the [Path] API, so it is able to take the case sensitivity of the filesystem into
   *   account (e.g., file `/a/b` is inside directory `/A` in case-insensitive filesystem).
   * - For other corner cases (e.g., hard/symbolic links), please refer to the javadoc of [Path.relativize] which this method uses.
   */
  @JvmStatic
  fun isFileInDirectory(fileOrDir: File, baseDir: File): Boolean {
    val relativePath =
      try {
        baseDir.toPath().relativize(fileOrDir.toPath()).toString()
      } catch (_: IllegalArgumentException) {
        // This exception is thrown from Path.relativize() (e.g., when one path is absolute and
        // the other is relative), so we return `false` in that case.
        return false
      }
    return relativePath.isNotEmpty() && !relativePath.startsWith("..")
  }

  /**
   * Returns `true` if the two files refer to the same physical file (or potentially the same physical file when created in the case that
   * the given files do not exist yet).
   *
   * This is the correct way to compare physical files, instead of using [File.equals] or similar variants.
   */
  @JvmStatic
  @Suppress("FileComparisons")
  fun isSameFile(file1: File, file2: File): Boolean {
    // The best ways to compare physical files are:
    //   1. java.nio.file.Files.isSameFile(file1.toPath(), file2.toPath())
    //   2. file1.getCanonicalFile().equals(file2.getCanonicalFile())
    // If the files exist, method 1 should be preferred (e.g., it compares hard links better).
    // If the files don't exist, method 1 may throw an exception, so method 2 should be used
    // instead. Caveat: In the rare cases that the non-existent files are later created as
    // hard/symbolic links to somewhere else, it may invalidate the result returned here.
    return try {
      if (file1.exists() && file2.exists()) {
        Files.isSameFile(file1.toPath(), file2.toPath())
      } else {
        file1.canonicalFile == file2.canonicalFile
      }
    } catch (e: IOException) {
      throw UncheckedIOException(e)
    }
  }

  /**
   * Creates a new [FileSystem] for a given ZIP file.
   *
   * Note that NIO filesystems are unique per URI, so the returned [FileSystem] should be closed as soon as possible.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun createZipFilesystem(archive: Path): FileSystem {
    val uri = URI.create("jar:${archive.toUri()}")
    return FileSystems.newFileSystem(uri, emptyMap<String, Any>())
  }

  /**
   * Appends a line to a file, followed by a newline. If the file exists and is not empty, a newline will be prepended if the file does not
   * already end with one.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun appendLine(file: File, line: String) {
    appendLine(file.toPath(), line)
  }

  /**
   * Appends a line to a file, followed by a newline. If the file exists and is not empty, a newline will be prepended if the file does not
   * already end with one.
   *
   * **Warning:** This method is not atomic. In a multithreaded environment, concurrent calls to this method for the same file may result in
   * incorrect behavior (e.g., extra or missing newlines). External synchronization is required for safe concurrent access.
   */
  @JvmStatic
  @Throws(IOException::class)
  fun appendLine(path: Path, line: String) {
    val newline = System.lineSeparator()
    val content =
      if (Files.exists(path) && isNotEmpty(path) && !endsWithNewline(path)) {
        newline + line + newline
      } else {
        line + newline
      }
    val bytes = content.toByteArray(StandardCharsets.UTF_8)
    Files.write(path, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
  }

  /** Checks if a file ends with the system-specific newline character. */
  @JvmStatic
  @Throws(IOException::class)
  fun endsWithNewline(path: Path): Boolean {
    val newlineBytes = System.lineSeparator().toByteArray(StandardCharsets.UTF_8)
    if (Files.size(path) < newlineBytes.size) {
      return false
    }
    return readLastBytesAsString(path, newlineBytes.size) == System.lineSeparator()
  }

  @Throws(IOException::class)
  private fun isNotEmpty(path: Path): Boolean {
    return Files.size(path) > 0
  }

  /** Reads the last [byteCount] bytes from the given file and returns them as a UTF-8 string. */
  @Throws(IOException::class)
  private fun readLastBytesAsString(path: Path, byteCount: Int): String {
    Files.newByteChannel(path, StandardOpenOption.READ).use { sbc ->
      sbc.position(sbc.size() - byteCount)
      val buffer = ByteBuffer.allocate(byteCount)
      sbc.read(buffer)
      buffer.flip()
      return StandardCharsets.UTF_8.decode(buffer).toString()
    }
  }
}
