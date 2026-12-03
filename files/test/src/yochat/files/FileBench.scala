package yochat.files

import java.nio.file.Files

/** Reproducible file-path benchmark: hash 64 MiB three times and report the median MiB/s. */
object FileBench:

  def main(args: Array[String]): Unit =
    val directory = Files.createTempDirectory("yochat-file-bench-")
    try
      val path = directory.resolve("bench.bin")
      val size = 64 * 1024 * 1024
      Files.write(path, Array.tabulate[Byte](size)(index => (index % 251).toByte))
      val samples = (1 to 3).map { _ =>
        val started = System.nanoTime()
        FilePaths.hashFile(path) match
          case Left(error) => throw new AssertionError(error.code)
          case Right(_)    => (System.nanoTime() - started) / 1_000_000.0
      }.sorted
      val median = samples(1)
      val mib    = size.toDouble / (1024.0 * 1024.0)
      println(f"FileBench hash_mib=$mib%.1f median_ms=$median%.1f throughput_mib_s=${mib / (median / 1000.0)}%.1f samples=${samples.map(value => f"$value%.1f").mkString(",")}")
    finally
      val stream = Files.walk(directory)
      try stream.sorted(java.util.Comparator.reverseOrder[java.nio.file.Path]()).forEach(value => Files.deleteIfExists(value))
      finally stream.close()
