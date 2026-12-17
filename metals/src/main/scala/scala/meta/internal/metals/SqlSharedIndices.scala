package scala.meta.internal.metals

import java.nio.file.Paths

import scala.meta.io.AbsolutePath

import dev.dirs.ProjectDirectories
import dev.dirs.jni.WindowsJni

object MetalsDirectories {

  // The JNI lookup, as in MetalsProjectDirectories: on Windows the default one
  // runs PowerShell before JDK 22 (#7078). Lazy, so a lookup that fails is an
  // exception H2ConnectionProvider recovers from, and not an
  // ExceptionInInitializerError.
  private lazy val projectDirectories = recoverable {
    ProjectDirectories.from(
      null,
      null,
      "metals",
      WindowsJni.getJdkAwareSupplier(),
    )
  }

  def getMetalsDirectory: AbsolutePath = {
    AbsolutePath(Paths.get(projectDirectories.dataDir))
  }

  /**
   * Runs `lookup`, turning a failure to load the JNI library into an exception
   * that `NonFatal` matches: `H2ConnectionProvider` falls back to the in-memory
   * database only for those.
   */
  def recoverable[A](lookup: => A): A =
    try lookup
    catch {
      case e: LinkageError =>
        throw new IllegalStateException(
          "Could not look up the Metals data directory",
          e,
        )
    }
}

class SqlSharedIndices
    extends H2ConnectionProvider(
      directory = MetalsDirectories.getMetalsDirectory,
      name = "metals-shared",
      migrations = "/shared-db/migration",
    ) {

  val jvmTypeHierarchy: JarIndexingInfo = new JarIndexingInfo(() => connect)
}
