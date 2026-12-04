package scala.meta.internal.metals.config

enum TargetBuildTool(name: String) {
  case Sbt extends TargetBuildTool("sbt")
  case Gradle extends TargetBuildTool("gradle")
  case Maven extends TargetBuildTool("mvn")
  case Mill extends TargetBuildTool("mill")
  case ScalaCli extends TargetBuildTool("scala-cli")
  case Bazel extends TargetBuildTool("bazel")
  case Deder extends TargetBuildTool("deder")
  case None extends TargetBuildTool("none")

  override def toString: String = name
}
