package yochat.files

import java.nio.file.Files

/** Small reproducible file-path benchmark: hash a 16 MiB file and report MiB/s. */
object FileBench:

  def main(args: Array[String]): Unit =
    val directory = Files.createTempDirectory("yochat-file-bench-")
    try
      val path = directory.resolve("bench.bin")
      val size = 16 * 1024 * 1024
      Files.write(path, Array.tabulate[Byte](size)(index => (index % 251).toByte))
      val started = System.nanoTime()
      val result  = FilePaths.hashFile(path)
      val elapsed = (System.nanoTime() - started) / 1_000_000.0
      result match
        case Left(error) => throw new AssertionError(error.code)
        case Right((_, bytes, leaves, _)) =>
          val mib = bytes.toDouble / (1024.0 * 1024.0)
          println(f"FileBench hash_mib=$mib%.1f elapsed_ms=$elapsed%.1f throughput_mib_s=${mib / (elapsed / 1000.0)}%.1f chunks=${leaves.size}")
    finally
      val stream = Files.walk(directory)
      try stream.sorted(java.util.Comparator.reverseOrder[java.nio.file.Path]()).forEach(value => Files.deleteIfExists(value))
      finally stream.close()
