package wvlet.uni.util

/**
  * Reads numbers of any size from text in untrusted input. Parsing takes time quadratic in the
  * number of digits, so 1 MB of digits would hold a thread for seconds.
  */
private[uni] object BigNumberText:
  /** The most digits in the text of a number */
  val MaxDigits = 10000

  /** Fails with a NumberFormatException, also when the text has more than MaxDigits digits */
  def toBigDecimal(s: String): BigDecimal =
    checkDigits(s, "BigDecimal")
    BigDecimal(s)

  /** Fails with a NumberFormatException, also when the text has more than MaxDigits digits */
  def toBigInt(s: String): BigInt =
    checkDigits(s, "BigInt")
    BigInt(s)

  /**
    * Counts the characters before the exponent, except for one sign and one decimal point. Zeros
    * count at both ends, since Scala.js is as slow with leading zeros as with other digits
    */
  private def checkDigits(s: String, typeName: String): Unit =
    if s.length > MaxDigits then
      val exponent = s.indexWhere(c => c == 'e' || c == 'E')
      var digits   =
        if exponent >= 0 then
          exponent
        else
          s.length
      if s.startsWith("-") || s.startsWith("+") then
        digits -= 1
      val point = s.indexOf('.')
      if point >= 0 && (exponent < 0 || point < exponent) then
        digits -= 1
      if digits > MaxDigits then
        throw NumberFormatException(
          s"Too many digits for ${typeName}: ${digits}, more than the limit of ${MaxDigits}"
        )

end BigNumberText
