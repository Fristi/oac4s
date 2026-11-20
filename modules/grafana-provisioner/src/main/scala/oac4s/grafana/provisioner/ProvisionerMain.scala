package oac4s.grafana.provisioner

import java.nio.file.Path

/** Applies a [[LockDir]] to Grafana.
  * {{{
  * provision --dir <lock dir> --url <grafana url> [--dry-run] [--prune] [--allow-ui-edits]
  *           [--token <t> | --user <u> --password <p>]
  * }}}
  * Credentials fall back to `GRAFANA_TOKEN`, then `GRAFANA_USER` / `GRAFANA_PASSWORD`; a token wins over basic auth.
  */
object ProvisionerMain:
  final case class Args(
      dir: Option[String] = None,
      url: Option[String] = None,
      dryRun: Boolean = false,
      prune: Boolean = false,
      allowUiEdits: Boolean = false,
      token: Option[String] = None,
      user: Option[String] = None,
      password: Option[String] = None
  )

  def parse(args: List[String]): Either[String, Args] =
    @annotation.tailrec
    def go(rest: List[String], acc: Args): Either[String, Args] = rest match
      case Nil                          => Right(acc)
      case "--dir" :: v :: t            => go(t, acc.copy(dir = Some(v)))
      case "--url" :: v :: t            => go(t, acc.copy(url = Some(v)))
      case "--token" :: v :: t          => go(t, acc.copy(token = Some(v)))
      case "--user" :: v :: t           => go(t, acc.copy(user = Some(v)))
      case "--password" :: v :: t       => go(t, acc.copy(password = Some(v)))
      case "--dry-run" :: t             => go(t, acc.copy(dryRun = true))
      case "--prune" :: t               => go(t, acc.copy(prune = true))
      case "--allow-ui-edits" :: t      => go(t, acc.copy(allowUiEdits = true))
      case other :: _                   => Left(s"unknown or incomplete argument: $other")
    go(args, Args())

  def auth(a: Args, env: String => Option[String]): Either[String, GrafanaAuth] =
    a.token.orElse(env("GRAFANA_TOKEN")).filter(_.nonEmpty).map(GrafanaAuth.Token(_))
      .orElse(for
        u <- a.user.orElse(env("GRAFANA_USER"))
        p <- a.password.orElse(env("GRAFANA_PASSWORD"))
      yield GrafanaAuth.Basic(u, p))
      .toRight("no credentials: pass --token or --user/--password, or set GRAFANA_TOKEN or GRAFANA_USER/GRAFANA_PASSWORD")

  def main(argv: Array[String]): Unit =
    val result = for
      a    <- parse(argv.toList)
      dir  <- a.dir.toRight("--dir is required")
      url  <- a.url.orElse(sys.env.get("GRAFANA_URL")).toRight("--url (or GRAFANA_URL) is required")
      auth <- auth(a, sys.env.get)
      _    <- run(a, dir, url, auth)
    yield ()
    result.left.foreach { msg =>
      System.err.println(msg)
      sys.exit(1)
    }

  private def run(a: Args, dir: String, url: String, auth: GrafanaAuth): Either[String, Unit] =
    LockDir.read(Path.of(dir)).flatMap { manifest =>
      try Right(runUnsafe(a, manifest, dir, url, auth))
      catch
        case e: java.net.ConnectException => Left(s"cannot reach Grafana at $url (${e.getClass.getSimpleName}); is it running?")
        case e: GrafanaApiException       => Left(e.getMessage)
        case e: IllegalArgumentException  => Left(e.getMessage)
    }

  private def runUnsafe(a: Args, manifest: Manifest, dir: String, url: String, auth: GrafanaAuth): Unit =
    val client   = GrafanaClient(url, auth)
    val opts     = ProvisionOptions(prune = a.prune, allowUiEdits = a.allowUiEdits)
    val changes  = Provisioner.plan(manifest, client, opts)
    println(s"Plan for $url from $dir:")
    changes.foreach(c => println(s"  $c"))
    val counts = changes.groupBy(_.action).view.mapValues(_.size).toMap.withDefaultValue(0)
    println(s"${counts(Action.Create)} to create, ${counts(Action.Update)} to update, ${counts(Action.Delete)} to delete, ${counts(Action.Unchanged)} unchanged.")
    if a.dryRun then println("Dry run: nothing applied.")
    else
      val done = Provisioner.apply(changes, client, opts)
      println(s"Applied ${done.size} change(s).")
