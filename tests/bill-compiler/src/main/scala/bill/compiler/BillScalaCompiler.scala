package bill.compiler

import java.util.{List => JList}

import scala.jdk.CollectionConverters._
import scala.reflect.internal.util.BatchSourceFile
import scala.reflect.io.VirtualFile
import scala.tools.nsc
import scala.tools.nsc.reporters.StoreReporter

import bill.api.BillCompiler
import bill.api.BillCompilerFactory
import bill.api.BillDiagnostic
import bill.api.BillDiagnostic.Severity
import bill.api.BillSource

/**
 * The Scala 2.13 compiler used by Bill.
 *
 * It must not share a classloader with the Scala 3 standard library of the
 * server, so Bill loads it in a separate one and talks to it only through the
 * Java interface of `bill-api`.
 */
final class BillScalaCompiler(classpath: String, outDir: String)
    extends BillCompiler {
  private val reporter = new StoreReporter(new nsc.Settings())
  private val global: nsc.Global = {
    val settings = new nsc.Settings()
    settings.classpath.value = classpath
    settings.Yrangepos.value = true
    settings.outdir.value = outDir
    new nsc.Global(settings, reporter)
  }

  override def compile(sources: JList[BillSource]): JList[BillDiagnostic] = {
    reporter.reset()
    val batch = sources.asScala.toList.map { source =>
      new BatchSourceFile(
        new VirtualFile(source.uri()),
        source.text().toCharArray,
      )
    }
    new global.Run().compileSources(batch)
    reporter.infos.toList.flatMap { info =>
      val pos = info.pos
      if (pos.isDefined) {
        def line(offset: Int) = pos.source.offsetToLine(offset)
        def column(offset: Int) =
          offset - pos.source.lineToOffset(line(offset))
        val start = if (pos.isRange) pos.start else pos.point
        val end = if (pos.isRange) pos.end else pos.point
        val severity = info.severity match {
          case reporter.ERROR => Severity.ERROR
          case reporter.WARNING => Severity.WARNING
          case reporter.INFO => Severity.INFO
          case _ => Severity.HINT
        }
        Some(
          new BillDiagnostic(
            pos.source.file.name,
            severity,
            line(start),
            column(start),
            line(end),
            column(end),
            info.msg,
          )
        )
      } else None
    }.asJava
  }

  override def hasErrors(): Boolean = reporter.hasErrors
}

final class BillScalaCompilerFactory extends BillCompilerFactory {
  override def create(classpath: String, outDir: String): BillCompiler =
    new BillScalaCompiler(classpath, outDir)
}
