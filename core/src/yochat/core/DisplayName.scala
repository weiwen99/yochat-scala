package yochat.core

// Name truncation walks UTF-8 code points with a bounded loop.
// scalafix:off DisableSyntax.var
// scalafix:off DisableSyntax.while

import java.nio.charset.StandardCharsets

/** Display-name policy shared by the wire descriptor and the download path (ADR-0017). A wire name is validated strictly; a name that is about
  * to be used as a local file name is sanitized first. Nothing here accepts a path.
  */
object DisplayName:

  val MaxBytes: Int = 120

  private val Reserved =
    Set("CON", "PRN", "AUX", "NUL") ++
      (1 to 9).map(index => s"COM$index") ++
      (1 to 9).map(index => s"LPT$index")

  /** Strict validation for a decoded descriptor. */
  def validate(name: String): Either[CoreError, String] =
    val bytes = name.getBytes(StandardCharsets.UTF_8).length
    if name.isEmpty then Left(CoreError.InvalidEncoding)
    else if bytes > MaxBytes then Left(CoreError.InvalidLength("display_name", MaxBytes, bytes.toLong))
    else if name == "." || name == ".." then Left(CoreError.InvalidEncoding)
    else if name.exists(character => character == '/' || character == '\\' || character == '\u0000') then Left(CoreError.InvalidEncoding)
    else if name.exists(character => Character.isISOControl(character)) then Left(CoreError.InvalidEncoding)
    else Right(name)

  /** Produce a safe local file name. Only letters, digits, `-`, `_`, `.` and spaces survive; leading/trailing dots and spaces are dropped; the
    * result never exceeds [[MaxBytes]] UTF-8 bytes and never splits a code point.
    */
  def sanitize(raw: String): String =
    val filtered = raw.filter(character =>
      Character.isLetterOrDigit(character) ||
        character == '-' ||
        character == '_' ||
        character == '.' ||
        character == ' '
    )
    val trimmed  = filtered
      .dropWhile(character => character == '.' || character == ' ')
      .reverse
      .dropWhile(character => character == '.' || character == ' ')
      .reverse
    val bounded  = truncate(if trimmed.isEmpty then "file" else trimmed)
    val reserved = if Reserved.contains(bounded.takeWhile(_ != '.').toUpperCase(java.util.Locale.ROOT)) then s"_$bounded" else bounded
    if reserved.isEmpty then "file" else truncate(reserved)

  def unique(name: String, exists: String => Boolean): String =
    if !exists(name) then name
    else
      val dot            = name.lastIndexOf('.')
      val (base, suffix) = if dot > 0 then (name.take(dot), name.drop(dot)) else (name, "")
      var index          = 2
      var candidate      = s"$base ($index)$suffix"
      while exists(candidate) do
        index += 1
        candidate = s"$base ($index)$suffix"
      candidate

  private def truncate(value: String): String =
    if value.getBytes(StandardCharsets.UTF_8).length <= MaxBytes then value
    else
      val builder  = new StringBuilder
      var used     = 0
      val iterator = value.codePoints().iterator()
      while iterator.hasNext && used < MaxBytes do
        val point = iterator.nextInt()
        val piece = new String(Character.toChars(point))
        val size  = piece.getBytes(StandardCharsets.UTF_8).length
        if used + size <= MaxBytes then
          builder.append(piece)
          used += size
      builder.toString
