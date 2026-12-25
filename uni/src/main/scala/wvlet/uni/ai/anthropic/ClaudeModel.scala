package wvlet.uni.ai.anthropic

/** What a Claude model accepts, from the version in its name */
private[anthropic] case class ClaudeModel(major: Int, minor: Int):
  private def since(majorVersion: Int, minorVersion: Int): Boolean =
    major > majorVersion || major == majorVersion && minor >= minorVersion

  /** Older models take `budget_tokens`, which newer ones reject */
  def hasAdaptiveThinking: Boolean = since(4, 6)
  def hasXhighEffort: Boolean      = since(4, 7)

  /** Rejects `temperature`, `top_p`, and `top_k` */
  def rejectsSampling: Boolean = since(4, 7)

  /** Thinks when a request has no `thinking` field */
  def thinksByDefault: Boolean = since(5, 0)

private[anthropic] object ClaudeModel:
  // claude-opus-4-8, us.anthropic.claude-sonnet-4-5-20250929-v1:0, claude-3-5-haiku@20241022
  private val versioned = """claude-(?:[a-z]+-)?([0-9]+)(?:[-.]([0-9]+))?""".r

  /** None for a model of another vendor, which a gateway may serve on the same API */
  def of(model: String): Option[ClaudeModel] = versioned
    .findFirstMatchIn(model)
    .filter(_.group(1).length <= 2)
    .map { m =>
      // Longer numbers are release dates
      val minor = Option(m.group(2)).filter(_.length <= 2).map(_.toInt).getOrElse(0)
      ClaudeModel(m.group(1).toInt, minor)
    }

end ClaudeModel
