package oac4s.grafana

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

object GrafanaUid:
  private val MaxLength = 40

  /** Grafana UID: `[a-zA-Z0-9-_]`, at most 40 chars. Longer ids are truncated and suffixed with a hash so they
    * stay unique and stable.
    */
  def apply(raw: String): String =
    val s = raw.replaceAll("[^a-zA-Z0-9_-]", "_")
    if s.length <= MaxLength then s
    else
      val hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))
        .take(4).map(b => f"${b & 0xff}%02x").mkString
      s"${s.take(MaxLength - hash.length - 1)}-$hash"
