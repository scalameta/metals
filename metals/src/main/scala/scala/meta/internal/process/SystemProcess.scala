package scala.meta.internal.process

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*
import scala.sys.process.BasicIO
import scala.util.Properties
import scala.util.Using
import scala.util.Using.Releasable
import scala.util.control.NonFatal

import scala.meta.internal.ansi.AnsiFilter
import scala.meta.io.AbsolutePath

trait SystemProcess {
  def complete: Future[Int]
  def inputStream: InputStream
  def outputStream: OutputStream
  def cancel: Unit
}

object SystemProcess {
  // Windows max cmd line length is 32767, which seems to be the least of the common shells.
  val processCmdCharLimit = 30000

  def run(
      cmd: List[String],
      cwd: AbsolutePath,
      redirectErrorOutput: Boolean,
      env: Map[String, String],
      processOut: Option[ProcessOutput] = Some(
        ProcessOutput.Lines(scribe.info(_))
      ),
      processErr: Option[String => Unit] = Some(scribe.error(_)),
      propagateError: Boolean = false,
      discardInput: Boolean = true,
      threadNamePrefix: String = "",
  )(using ExecutionContext): SystemProcess = {

    try {
      val builder = new ProcessBuilder(cmd.asJava)
      builder.directory(cwd.toNIO.toFile)
      val envMap = builder.environment()
      envMap.putAll(env.asJava)
      envMap.put("PWD", cwd.toString())

      builder.redirectErrorStream(redirectErrorOutput)
      val ps = builder.start()
      wrapProcess(
        ps,
        redirectErrorOutput,
        processOut,
        processErr,
        discardInput,
        threadNamePrefix,
      )
    } catch {
      case NonFatal(e) =>
        if (propagateError) throw e
        else {
          scribe.error(s"Running process '${cmd.mkString(" ")}' failed", e)
          Failed
        }
    }

  }

  def wrapProcess(
      ps: Process,
      redirectErrorOutput: Boolean,
      processOut: Option[ProcessOutput],
      processErr: Option[String => Unit],
      discardInput: Boolean,
      threadNamePrefix: String,
  )(using ExecutionContext): SystemProcess = {
    def spawnReader(name: String)(body: => Unit): Thread = {
      val thread = new Thread {
        override def run(): Unit =
          try body
          catch {
            case _: IOException => // that's ok, happens on cancel
            case NonFatal(e) =>
              scribe.error("Unexpected error in reading out", e)
          }
      }
      if (threadNamePrefix.nonEmpty)
        thread.setName(s"$threadNamePrefix-$name")
      thread.setDaemon(true)
      thread.start()
      thread
    }

    def readOutput(
        name: String,
        stream: InputStream,
        f: String => Unit,
    ): Thread = {
      val filter = AnsiFilter()
      // use scala.sys.process implementation
      spawnReader(name)(BasicIO.processFully(line => f(filter(line)))(stream))
    }

    def readRawOutput(
        name: String,
        stream: InputStream,
        out: OutputStream,
    ): Thread = {
      // `out` is caller-owned, so it is released by flushing
      given flushSink: Releasable[OutputStream] = _.flush()
      spawnReader(name)(
        Using.resource(stream)(in => Using.resource(out)(in.transferTo)): Unit
      )
    }

    if (discardInput) {
      // sbt might ask - Project loading failed: (r)etry, (q)uit, (l)ast, or (i)gnore? (default: r)
      // and stuck there
      ps.getOutputStream().close
    }

    val stdoutReader = processOut.map {
      case ProcessOutput.Lines(f) =>
        readOutput("stdout", ps.getInputStream(), f)
      case ProcessOutput.RawBytes(sink) =>
        readRawOutput("stdout", ps.getInputStream(), sink)
    }
    val outReaders = List(
      stdoutReader,
      if (redirectErrorOutput) None
      else processErr.map(f => readOutput("stderr", ps.getErrorStream(), f)),
    ).flatten

    new SystemProcess {

      override def complete: Future[Int] = {
        Future {
          val exitCode = ps.waitFor()
          outReaders.foreach(_.join())
          exitCode
        }
      }

      override def inputStream: InputStream =
        ps.getInputStream
      override def outputStream: OutputStream =
        ps.getOutputStream

      override def cancel: Unit = {
        if (!Properties.isWin) SystemProcess.interrupt(ps.pid())
        if (!ps.waitFor(2, TimeUnit.SECONDS)) {
          SystemProcess.destroyTree(ps, forcibly = false)
          if (!ps.waitFor(200, TimeUnit.MILLISECONDS))
            SystemProcess.destroyTree(ps, forcibly = true)
        }
        outReaders.foreach(_.interrupt())
      }
    }
  }

  private def interrupt(pid: Long): Unit =
    try {
      new ProcessBuilder("kill", "-INT", pid.toString).start().waitFor()
      ()
    } catch {
      case NonFatal(_) => ()
    }

  private def destroyTree(ps: Process, forcibly: Boolean): Unit = {
    ps.toHandle.descendants().forEach { handle =>
      if (forcibly) handle.destroyForcibly(): Unit else handle.destroy(): Unit
    }
    if (forcibly) ps.destroyForcibly(): Unit else ps.destroy(): Unit
  }

  val Failed: SystemProcess =
    new SystemProcess {
      override def complete: Future[Int] = Future.successful(1)
      override def inputStream: InputStream =
        new InputStream {
          override def read() = -1
          override def read(b: Array[Byte], off: Int, len: Int) = -1
        }
      override def outputStream: OutputStream =
        new OutputStream {
          override def write(value: Int): Unit = {}
          override def write(b: Array[Byte], off: Int, len: Int): Unit = {}
        }
      override def cancel: Unit = ()
    }
}
