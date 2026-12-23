package scala.meta.internal.metals.config

final case class MbtConfig(
    importGeneratedSources: Boolean = false,
    semanticdbCacheEnabled: Boolean = false,
    semanticdbCacheMaxSize: Int = MbtConfig.DefaultSemanticdbCacheMaxSize,
    referencesTimeoutSeconds: Int = 20,
)

object MbtConfig {

  /**
   * Keeps the in-memory cache at around 3GB at most. Full documents of large Java
   * files were measured to take about 0.5MB on average, most of the cached
   * documents are smaller, since they don't include local symbols.
   */
  val DefaultSemanticdbCacheMaxSize: Int = 6000

  def default: MbtConfig = MbtConfig()
}
