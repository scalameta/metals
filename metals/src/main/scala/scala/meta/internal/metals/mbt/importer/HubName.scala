package scala.meta.internal.metals.mbt.importer

/**
 * A rules_jvm_external hub's apparent repository name, already canonicalized
 * (trailing `+`/`~` segment, `unpinned_` prefix stripped) via
 * [[HubName.fromDirOrLabel]].
 */
opaque type HubName = String

object HubName {
  def apply(value: String): HubName = value

  extension (name: HubName) def value: String = name

  def fromDirOrLabel(raw: String): HubName =
    apparentRepoName(raw).stripPrefix("unpinned_")

  private def apparentRepoName(dirName: String): String =
    dirName.split("[+~]").lastOption.getOrElse(dirName)
}
