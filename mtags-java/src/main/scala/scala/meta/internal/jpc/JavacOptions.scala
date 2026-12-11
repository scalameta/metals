package scala.meta.internal.jpc

import scala.annotation.tailrec

import org.slf4j.Logger

object JavacOptions {

  /**
   * Drops options that javac does not recognize, for example ECJ flags such
   * as `-err:all` that end up in the build's options. Passing them to
   * `JavaCompiler.getTask` would throw `IllegalArgumentException: invalid flag`.
   *
   * Options that take an argument keep it, unless it was passed inline
   * (`--release=17`). An option with a missing argument is dropped.
   */
  def dropUnsupported(options: List[String], logger: Logger): List[String] = {
    @tailrec
    def loop(
        remaining: List[String],
        kept: List[String],
        dropped: List[String]
    ): (List[String], List[String]) =
      remaining match {
        case Nil => (kept.reverse, dropped.reverse)
        case option :: rest =>
          val arity = argumentCount(option)
          if (arity < 0) {
            loop(rest, kept, option :: dropped)
          } else if (arity == 0 || hasInlineArgument(option)) {
            loop(rest, option :: kept, dropped)
          } else
            rest match {
              case arg :: tail => loop(tail, arg :: option :: kept, dropped)
              case Nil =>
                logger.warn(
                  s"Dropping javac option '$option' with missing argument for the Java presentation compiler"
                )
                (kept.reverse, dropped.reverse)
            }
      }
    val (kept, dropped) = loop(options, Nil, Nil)
    if (dropped.nonEmpty) {
      val droppedList = dropped.mkString("'", "', '", "'")
      logger.warn(
        s"Dropping unsupported javac options for the Java presentation compiler: $droppedList"
      )
    }
    kept
  }

  /**
   * Number of arguments the option takes, or -1 when javac does not support
   * it. Some options, such as `-encoding` or `-classpath`, are only known to
   * the file manager.
   */
  private def argumentCount(option: String): Int = {
    val compilerArity = JavaMetalsCompiler.COMPILER.isSupportedOption(option)
    if (compilerArity >= 0) compilerArity
    else JavaMetalsCompiler.STANDARD_FILE_MANAGER.isSupportedOption(option)
  }

  // javac reports an argument for `--release=17` and `-Xbootclasspath/a:path`
  // even though it is inline.
  private def hasInlineArgument(option: String): Boolean =
    option.contains(':') || (option.startsWith("--") && option.contains('='))
}
