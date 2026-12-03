package yochat.files

// Imperative boundary: streaming hash and path walking.
// scalafix:off DisableSyntax.var
// scalafix:off DisableSyntax.while

import java.nio.file.{Files, LinkOption, Path, StandardOpenOption}

import scodec.bits.ByteVector

import yochat.core.{DisplayName, FileDescriptor, Merkle}

/** Share-root boundary and file hashing. Every list/open call re-resolves the target with `toRealPath` and compares path components, never
  * string prefixes. Frames only ever carry names, sizes and share-relative paths.
  */
object FilePaths:

  val MaxDirectoryEntries: Int = 10_000

  final case class ResolvedFile(path: Path, size: Long)
  final case class Entry(name: String, isDir: Boolean, size: Long)
  final case class Listing(entries: Vector[Entry], next: Option[String], skippedSymlinks: Int)

  def registerRoot(raw: String): Either[FileError, Path] =
    val path = Path.of(raw)
    if !path.isAbsolute then Left(FileError.OutsideRoot)
    else
      val normalized = path.normalize()
      if normalized.getNameCount == 0 then Left(FileError.OutsideRoot)
      else
        val absolute  = normalized.toAbsolutePath
        val forbidden = Vector("/", "/etc", "/proc", "/sys", "/dev")
        if forbidden.exists(prefix => absolute.startsWith(Path.of(prefix)) && (prefix != "/" || absolute.getNameCount == 0)) then
          Left(FileError.OutsideRoot)
        else
          try
            if Files.isSymbolicLink(absolute) then Left(FileError.OutsideRoot)
            else if !Files.exists(absolute, LinkOption.NOFOLLOW_LINKS) then Left(FileError.NotFound)
            else Right(absolute.toRealPath())
          catch case _: java.io.IOException => Left(FileError.Storage)

  def resolve(root: Path, relative: String): Either[FileError, Path] =
    if relative.isEmpty then Right(root)
    else
      val candidate = Path.of(relative)
      if candidate.isAbsolute || relative.contains('\u0000') then Left(FileError.OutsideRoot)
      else if relative.split('/').exists(component => component == "..") then Left(FileError.OutsideRoot)
      else
        try
          val target = root.resolve(candidate).normalize()
          if !target.startsWith(root) then Left(FileError.OutsideRoot)
          else if !Files.exists(target, LinkOption.NOFOLLOW_LINKS) then Left(FileError.Changed)
          else
            val real = target.toRealPath()
            if real.startsWith(root) then Right(real) else Left(FileError.OutsideRoot)
        catch case _: java.io.IOException => Left(FileError.Storage)

  def list(root: Path, relative: String, cursor: Option[String], limit: Int): Either[FileError, Listing] =
    resolve(root, relative).flatMap { directory =>
      if !Files.isDirectory(directory) then Left(FileError.Changed)
      else
        try
          val stream = Files.list(directory)
          try
            val all     = stream.iterator()
            val builder = Vector.newBuilder[Entry]
            var skipped = 0
            var count   = 0
            while all.hasNext do
              val path = all.next()
              if count < MaxDirectoryEntries then
                count += 1
                val name = path.getFileName.toString
                if Files.isSymbolicLink(path) then
                  try
                    val real = path.toRealPath()
                    if !real.startsWith(root) then skipped += 1
                    else
                      val isDir = Files.isDirectory(real)
                      val size  = if isDir then 0L else Files.size(real)
                      builder += Entry(name, isDir, size)
                  catch case _: java.io.IOException => skipped += 1
                else
                  val isDir = Files.isDirectory(path)
                  val size  = if isDir then 0L else Files.size(path)
                  builder += Entry(name, isDir, size)
            val sorted  = builder.result().sortBy(_.name)
            val after   = cursor.fold(sorted)(value => sorted.dropWhile(_.name <= value))
            val page    = after.take(math.max(1, limit))
            val next    = if after.size > page.size then page.lastOption.map(_.name) else None
            Right(Listing(page, next, skipped))
          finally stream.close()
        catch case _: java.io.IOException => Left(FileError.Storage)
    }

  def hashFile(path: Path): Either[FileError, (ByteVector, Long, Vector[ByteVector], ByteVector)] =
    try
      val size = Files.size(path)
      if size > FileDescriptor.MaxSize then Left(FileError.Changed)
      else
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val leaves = Vector.newBuilder[ByteVector]
        val input  = Files.newInputStream(path, StandardOpenOption.READ)
        try
          val buffer = new Array[Byte](FileDescriptor.ChunkSize)
          var read   = 0
          var total  = 0L
          while { read = input.read(buffer); read >= 0 } do
            if read > 0 then
              val chunk = ByteVector.view(java.util.Arrays.copyOf(buffer, read))
              digest.update(buffer, 0, read)
              leaves += Merkle.leafHash(chunk)
              total += read.toLong
          val values = leaves.result()
          if total != size then Left(FileError.Changed)
          else
            val contentId = ByteVector.view(digest.digest())
            Right((contentId, size, values, Merkle.root(values)))
        finally input.close()
    catch case _: java.io.IOException => Left(FileError.Storage)

  def readChunk(path: Path, index: Int, chunkSize: Int, size: Long): Either[FileError, ByteVector] =
    val offset = index.toLong * chunkSize.toLong
    if offset >= size && size > 0L then Left(FileError.Changed)
    else
      val length = math.min(chunkSize.toLong, math.max(0L, size - offset)).toInt
      try
        val channel = java.nio.channels.FileChannel.open(path, StandardOpenOption.READ)
        try
          val buffer = java.nio.ByteBuffer.allocate(length)
          var read   = 0
          while read < length do
            val current = channel.read(buffer, offset + read.toLong)
            if current < 0 then read = length
            else read += current
          Right(ByteVector.view(buffer.array()))
        finally channel.close()
      catch case _: java.io.IOException => Left(FileError.Storage)

  def contentId(path: Path): Either[FileError, ByteVector] =
    try
      val digest = java.security.MessageDigest.getInstance("SHA-256")
      val input  = Files.newInputStream(path, StandardOpenOption.READ)
      try
        val buffer = new Array[Byte](1 << 20)
        var read   = 0
        while { read = input.read(buffer); read >= 0 } do if read > 0 then digest.update(buffer, 0, read)
        Right(ByteVector.view(digest.digest()))
      finally input.close()
    catch case _: java.io.IOException => Left(FileError.Storage)

  def atomicDownloadPath(downloads: Path, displayName: String): Path =
    val base = DisplayName.sanitize(displayName)
    Files.createDirectories(downloads)
    val name = DisplayName.unique(base, candidate => Files.exists(downloads.resolve(candidate)))
    downloads.resolve(name)

  def partialPath(downloads: Path, downloadId: ByteVector): Path =
    Files.createDirectories(downloads.resolve(".partial"))
    downloads.resolve(".partial").resolve(downloadId.toHex)
