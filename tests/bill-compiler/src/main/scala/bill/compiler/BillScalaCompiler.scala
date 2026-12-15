package bill.compiler

import scala.reflect.internal.util.BatchSourceFile
import scala.reflect.io.VirtualFile
import scala.tools.nsc
import scala.tools.nsc.reporters.StoreReporter

/**
 * The Scala 2.13 compiler used by Bill.
 *
 * It must not share a classloader with the Scala 3 standard library of the
 * server, so Bill loads it in a separate one and talks to it only through JDK
 * types: sources are passed as alternating uri and text, and every diagnostic
 * comes back as `uri, severity, startLine, startColumn, endLine, endColumn,
 * message`.
 */
final class BillScalaCompiler(classpath: String, outDir: String) {
  private val reporter = new StoreReporter(new nsc.Settings())
  private val global: nsc.Global = {
    val settings = new nsc.Settings()
    settings.classpath.value = classpath
    settings.Yrangepos.value = true
    settings.outdir.value = outDir
    new nsc.Global(settings, reporter)
  }

  def compile(uriAndText: Array[String]): Array[Array[String]] = {
    reporter.reset()
    val sources = uriAndText.grouped(2).map { case Array(uri, text) =>
      new BatchSourceFile(new VirtualFile(uri), text.toCharArray)
    }
    new global.Run().compileSources(sources.toList)
    reporter.infos.toArray.flatMap { info =>
      val pos = info.pos
      if (pos.isDefined) {
        def line(offset: Int) = pos.source.offsetToLine(offset)
        def column(offset: Int) =
          offset - pos.source.lineToOffset(line(offset))
        val start = if (pos.isRange) pos.start else pos.point
        val end = if (pos.isRange) pos.end else pos.point
        val severity = info.severity match {
          case reporter.ERROR => "ERROR"
          case reporter.WARNING => "WARNING"
          case reporter.INFO => "INFO"
          case _ => "HINT"
        }
        Some(
          Array(
            pos.source.file.name,
            severity,
            line(start).toString,
            column(start).toString,
            line(end).toString,
            column(end).toString,
            info.msg,
          )
        )
      } else None
    }
  }

  def hasErrors: Boolean = reporter.hasErrors
}
