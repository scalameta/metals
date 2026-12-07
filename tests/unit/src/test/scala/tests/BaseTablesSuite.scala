package tests

import java.nio.file.Files

import scala.compiletime.uninitialized

import scala.meta.internal.metals.RecursivelyDelete
import scala.meta.internal.metals.Tables
import scala.meta.internal.metals.logging.MetalsLogger
import scala.meta.io.AbsolutePath

abstract class BaseTablesSuite extends BaseSuite {
  MetalsLogger.updateDefaultFormat()
  var workspace: AbsolutePath = uninitialized
  var tables: Tables = uninitialized
  var time = new FakeTime
  override def beforeEach(connect: BeforeEach): Unit = {
    workspace = AbsolutePath(Files.createTempDirectory("metals"))
    time.reset()
    tables = new Tables(
      workspace,
      time,
    )
    tables.connect()
  }
  override def afterEach(context: AfterEach): Unit = {
    tables.cancel()
    RecursivelyDelete(workspace)
  }
}
