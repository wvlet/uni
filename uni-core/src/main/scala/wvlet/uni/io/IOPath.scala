/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package wvlet.uni.io

/**
  * Cross-platform path abstraction. Represents a file or directory path that works consistently
  * across JVM, Scala.js (Node.js and browser), and Scala Native.
  */
case class IOPath(segments: Seq[String], isAbsolute: Boolean):
  /**
    * Returns the path as a string using the platform-specific separator.
    */
  def path: String =
    val sep = IOPath.separator
    if isAbsolute then
      if hasUnc then
        // A UNC path (e.g., \\server\share\dir) keeps its two leading separators
        (segments.head.replace("/", sep) +: segments.tail).mkString(sep)
      else if IOPath.isWindows && hasDrive then
        // Windows absolute path with drive letter (e.g., C:\foo\bar). A drive root keeps its
        // separator: `C:` alone means the current folder on drive C, not its root
        if isDriveRoot then
          segments.head + sep
        else
          segments.mkString(sep)
      else
        // Unix absolute path (e.g., /foo/bar)
        sep + segments.mkString(sep)
    else
      relativePath(sep)

  /**
    * Returns the path as a POSIX string (using forward slashes).
    */
  def posixPath: String =
    if isAbsolute then
      if hasUnc then
        // A UNC root is stored as //server/share
        segments.mkString("/")
      else if hasDrive then
        // Windows drive letter - convert backslash style. A drive root renders as `C:/`
        if isDriveRoot then
          segments.head + "/"
        else
          segments.mkString("/")
      else
        "/" + segments.mkString("/")
    else
      relativePath("/")

  /**
    * A drive-relative path joins its drive to the rest without a separator (`C:foo`), because
    * `C:\foo` would be an absolute path
    */
  private def relativePath(sep: String): String =
    if isDriveRelative then
      segments.head + segments.tail.mkString(sep)
    else
      segments.mkString(sep)

  /**
    * Returns the file name (last segment of the path).
    */
  def fileName: String = segments.lastOption.getOrElse("")

  /**
    * Returns the file extension (without the dot), or empty string if none.
    */
  def extension: String =
    val name = fileName
    val idx  = name.lastIndexOf('.')
    if idx > 0 then
      name.substring(idx + 1)
    else if idx == 0 && name.length > 1 then
      name.substring(1) // Handle dotfiles like .gitignore -> gitignore
    else
      ""

  /**
    * Returns the file name without extension.
    */
  def baseName: String =
    val name = fileName
    val idx  = name.lastIndexOf('.')
    if idx > 0 then
      name.substring(0, idx)
    else if idx == 0 then
      "" // Handle dotfiles like .gitignore
    else
      name

  /**
    * Returns the parent path, or None if this is the root or has no parent.
    */
  def parent: Option[IOPath] =
    if segments.isEmpty || isRootSegment then
      None
    else if segments.size == 1 then
      if isAbsolute then
        Some(IOPath(Seq.empty, isAbsolute = true))
      else
        None
    else
      Some(IOPath(segments.dropRight(1), isAbsolute))

  /**
    * Resolves a child path relative to this path.
    */
  def resolve(child: String): IOPath = resolve(IOPath.parse(child))

  /**
    * Resolves a child path relative to this path.
    */
  def resolve(child: IOPath): IOPath =
    if child.isAbsolute then
      child
    else if child.isDriveRelative then
      // `C:foo` continues a path on drive C, and names its own location on any other path
      if drive.exists(_.equalsIgnoreCase(child.segments.head)) then
        IOPath(segments ++ child.segments.tail, isAbsolute)
      else
        child
    else
      IOPath(segments ++ child.segments, isAbsolute)

  /**
    * Alias for resolve.
    */
  def /(child: String): IOPath = resolve(child)

  /**
    * Alias for resolve.
    */
  def /(child: IOPath): IOPath = resolve(child)

  /**
    * Returns the path relative to the given base path.
    */
  def relativeTo(base: IOPath): IOPath =
    if isAbsolute != base.isAbsolute then
      this // Cannot relativize paths with different absolute status
    else if !hasSameRoot(base) then
      // No relative path leads to another drive or share (`C:\a` from `D:\b`, or `C:foo` from `foo`)
      this
    else
      // Same root, or none: compare the folders after it
      val skip               = rootName.size
      val own                = segments.drop(skip)
      val from               = base.segments.drop(skip)
      val commonPrefixLength = own.zip(from).takeWhile((a, b) => a == b).length
      val ups                = Seq.fill(from.length - commonPrefixLength)("..")
      IOPath(ups ++ own.drop(commonPrefixLength), isAbsolute = false)

  /**
    * Normalizes the path by resolving `.` and `..` segments.
    */
  def normalize: IOPath =
    val normalized =
      segments.foldLeft(List.empty[String]) { (acc, segment) =>
        segment match
          case "." =>
            acc
          // `C:..` is above the current folder on drive C, so `..` right after the drive stays
          case ".." if acc.nonEmpty && acc.last != ".." && !(isDriveRelative && acc.size == 1) =>
            // `..` at a drive or share root stays at the root, as `..` at `/` does
            if acc.size == 1 && hasRoot then
              acc
            else
              acc.dropRight(1)
          case ".." if !isAbsolute =>
            acc :+ ".."
          case ".." =>
            acc // Ignore .. at root
          case s =>
            acc :+ s
      }
    IOPath(normalized, isAbsolute)

  /**
    * Returns true if this path starts with the given path. As on Windows, the case of a drive or of
    * a UNC server and share doesn't matter, while `==` compares them exactly.
    */
  def startsWith(other: IOPath): Boolean = IOPath(segments.take(other.segments.length), isAbsolute)
    .isSamePath(other)

  /**
    * Returns true if this path ends with the given path. The case of a drive or a UNC share is
    * ignored as in [[startsWith]].
    */
  def endsWith(other: IOPath): Boolean =
    isSamePath(other) ||
      (!other.isAbsolute && segments.takeRight(other.segments.length) == other.segments)

  /**
    * Returns the number of segments in the path.
    */
  def segmentCount: Int = segments.length

  /**
    * Returns the root path if this is an absolute path, None otherwise.
    */
  def root: Option[IOPath] =
    if isAbsolute then
      if hasRoot then
        // Windows drive root or UNC share root
        Some(IOPath(Seq(segments.head), isAbsolute = true))
      else
        Some(IOPath(Seq.empty, isAbsolute = true))
    else
      None

  /**
    * True for an absolute path whose first segment is a Windows drive (`C:`), matching how
    * [[IOPath.parse]] detects one
    */
  private def hasDrive: Boolean =
    isAbsolute && segments.headOption.exists(s => s.length >= 2 && s.charAt(1) == ':')

  /**
    * True for a Windows drive-relative path such as `C:foo` or `C:`: a path under the current
    * folder of drive C. It is relative, and its first segment is the drive
    */
  private def isDriveRelative: Boolean =
    !isAbsolute && segments.headOption.exists(IOPath.isDriveSegment)

  /** The drive (`C:`) of an absolute drive path or a drive-relative path */
  private def drive: Option[String] =
    if hasDrive || isDriveRelative then
      segments.headOption
    else
      None

  /** The drive or the UNC share */
  private def rootName: Option[String] = drive
    .filter(IOPath.isDriveSegment) // `/a:b` is a plain folder on Linux and macOS
    .orElse(segments.headOption.filter(_ => hasUnc))

  /** Whether both paths have no drive or UNC share, or the same one when ignoring its case */
  private def hasSameRoot(other: IOPath): Boolean =
    rootName.size == other.rootName.size &&
      rootName.zip(other.rootName).forall((a, b) => a.equalsIgnoreCase(b))

  /** Equality that ignores the case of the drive or the UNC share */
  private def isSamePath(other: IOPath): Boolean =
    isAbsolute == other.isAbsolute && hasSameRoot(other) &&
      segments.drop(rootName.size) == other.segments.drop(rootName.size)

  /** True for a drive root such as `C:\` */
  private def isDriveRoot: Boolean = hasDrive && segments.size == 1 && segments.head.length == 2

  /**
    * True for an absolute path whose first segment is a UNC share root (`//server/share`), matching
    * how [[IOPath.parse]] stores one
    */
  private def hasUnc: Boolean = isAbsolute && segments.headOption.exists(_.startsWith("//"))

  /** True when the first segment is a root of its own: a drive or a UNC share */
  private def hasRoot: Boolean = hasDrive || hasUnc

  /** True for a root with no parent: `C:\` or `\\server\share` */
  private def isRootSegment: Boolean = isDriveRoot || (hasUnc && segments.size == 1)

  override def toString: String = path

end IOPath

object IOPath:
  /**
    * Platform-specific path separator. Set by platform implementations.
    */
  var separator: String = "/"

  /**
    * Whether the current platform is Windows. Set by platform implementations.
    */
  var isWindows: Boolean = false

  /**
    * Parses a path string into an IOPath.
    */
  def parse(pathStr: String): IOPath =
    if pathStr.isEmpty then
      IOPath(Seq.empty, isAbsolute = false)
    else
      // Normalize separators
      val normalized = stripWin32Prefix(pathStr).replace("\\", "/")

      def split(s: String): Seq[String] = s.split("/").filter(_.nonEmpty).toSeq
      val parts                         = split(normalized)
      if isUnc(pathStr, normalized, parts) then
        // A UNC path (\\server\share\dir): the server and share form the root segment
        IOPath(s"//${parts(0)}/${parts(1)}" +: parts.drop(2), isAbsolute = true)
      else if normalized.length >= 2 && normalized.charAt(0) != '/' && normalized.charAt(1) == ':'
      then
        // A Windows drive letter. `C:\foo` is absolute, while `C:foo` and `C:` are drive-relative:
        // they name a path under the current folder of drive C, so they stay relative
        val rest = normalized.substring(2)
        IOPath(normalized.substring(0, 2) +: split(rest), isAbsolute = rest.startsWith("/"))
      else
        IOPath(parts, isAbsolute = normalized.startsWith("/"))

  /**
    * True for a UNC path with both a server and a share. `\\server\share` is UNC on every platform,
    * since no POSIX file system lists a path in that form. `//server/share` is UNC only on Windows:
    * Linux and macOS read it as `/server/share` and list its files that way, so a UNC root there
    * would not match its own children. [[stripWin32Prefix]] has already turned
    * `\\?\UNC\server\share` into `\\server\share`; the forward-slash `//?/` and `//./` stay POSIX
    * paths.
    */
  private def isUnc(pathStr: String, normalized: String, parts: Seq[String]): Boolean =
    (pathStr.startsWith("\\\\") || IOPath.isWindows) && normalized.startsWith("//") &&
      !normalized.startsWith("///") && parts.size >= 2 && parts(0) != "?" && parts(0) != "."

  /**
    * Removes the Windows `\\?\` (extended-length) or `\\.\` (device) prefix from a drive or UNC
    * path: `\\?\C:\x` becomes `C:\x`, and `\\?\UNC\server\share\x` becomes `\\server\share\x`. The
    * prefix only lifts the 260-character limit of Win32 calls, and the JVM, Node.js, and Windows
    * add it back where they need it. Other prefixed paths, such as `\\.\pipe\name` or
    * `\\?\Volume{...}\`, name devices or volumes that IOPath can't represent, so they are rejected.
    * Only the backslash form is a prefix: `//?/x` stays a POSIX path.
    */
  private[uni] def stripWin32Prefix(pathStr: String): String =
    if !(pathStr.startsWith("\\\\?\\") || pathStr.startsWith("\\\\.\\")) then
      pathStr
    else
      val rest                   = pathStr.substring(4)
      def isSep(i: Int): Boolean =
        rest.length > i && (rest.charAt(i) == '\\' || rest.charAt(i) == '/')
      // `\\.\C:` without a separator opens the volume itself, not its root folder
      val isDrive = rest.length >= 3 && rest.charAt(0).isLetter && rest.charAt(1) == ':' && isSep(2)
      val isUnc   = rest.take(3).equalsIgnoreCase("UNC") && isSep(3) && rest.length > 4
      if isDrive then
        rest
      else if isUnc then
        s"\\\\${rest.substring(4)}"
      else
        val prefix = pathStr.take(4)
        throw IllegalArgumentException(
          s"IOPath can't represent the Windows device path ${pathStr}: only a drive or UNC path can follow ${prefix}"
        )

  /**
    * Creates an IOPath from the given path string.
    */
  def apply(pathStr: String): IOPath = parse(pathStr)

  /** A Windows drive segment such as `C:` */
  private def isDriveSegment(s: String): Boolean = s.length == 2 && s.charAt(1) == ':'

  /**
    * Creates an IOPath by joining multiple path segments.
    */
  def of(first: String, rest: String*): IOPath =
    rest.foldLeft(parse(first))((path, segment) => path.resolve(segment))

  /**
    * Returns the current working directory. Implemented by platform-specific code.
    */
  def currentDir: IOPath = FileSystem.currentDirectory

  /**
    * Returns the user's home directory. Implemented by platform-specific code.
    */
  def homeDir: IOPath = FileSystem.homeDirectory

  /**
    * Returns the system's temporary directory. Implemented by platform-specific code.
    */
  def tempDir: IOPath = FileSystem.tempDirectory

end IOPath
