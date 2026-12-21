package tests.mcp

import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import io.modelcontextprotocol.spec.McpSchema.InitializeResult
import tools.jackson.databind.ObjectMapper

abstract class TestMcpBaseClient(using protected val ec: ExecutionContext) {

  protected val objectMapper: ObjectMapper = new ObjectMapper()

  protected def callTool(
      toolName: String,
      params: tools.jackson.databind.node.ObjectNode,
  ): Future[List[String]]

  def initialize(): Future[InitializeResult]

  def shutdown(): Future[Unit]

  def findDep(
      organization: String,
      name: Option[String] = None,
      version: Option[String] = None,
  ): Future[List[String]] = {
    val params = objectMapper.createObjectNode()
    params.put("organization", organization)
    name.foreach(n => params.put("name", n))
    version.foreach(v => params.put("version", v))
    callTool("find-dep", params)
  }

  def compileFile(filePath: String): Future[String] = {
    val params = objectMapper.createObjectNode()
    params.put("fileInFocus", filePath)
    callTool("compile-file", params).map(_.mkString)
  }

  def compileModule(module: String): Future[String] = {
    val params = objectMapper.createObjectNode()
    params.put("module", module)
    callTool("compile-module", params).map(_.mkString)
  }

  def compileFull(): Future[String] = {
    val params = objectMapper.createObjectNode()
    callTool("compile-full", params).map(_.mkString)
  }

  def globSearch(query: String): Future[String] = {
    val params = objectMapper.createObjectNode()
    params.put("query", query)
    callTool("glob-search", params).map(_.mkString)
  }

  def listModules(): Future[String] = {
    val params = objectMapper.createObjectNode()
    callTool("list-modules", params).map(_.mkString)
  }

  def doctor(
      target: Option[String] = None,
      includeHealthy: Option[Boolean] = None,
  ): Future[String] = {
    val params = objectMapper.createObjectNode()
    target.foreach(params.put("target", _))
    includeHealthy.foreach(params.put("include_healthy", _))
    callTool("doctor", params).map(_.mkString)
  }

  def formatWithSelectors(
      files: Option[List[String]] = None,
      all: Boolean = false,
  ): Future[String] = {
    val params = objectMapper.createObjectNode()
    files.foreach { filePaths =>
      val array = params.putArray("files")
      filePaths.foreach(filePath => array.add(filePath))
    }
    if (all) params.put("all", true)
    callTool("format-file", params).map(_.mkString)
  }

  def formatFiles(filePaths: List[String]): Future[String] =
    formatWithSelectors(files = Some(filePaths))

  def formatAll(): Future[String] = formatWithSelectors(all = true)

  def generateScalafixRule(
      ruleImplementation: String,
      description: String,
      sampleCode: Option[String] = None,
  ): Future[String] = {
    val params = objectMapper.createObjectNode()
    params.put("ruleImplementation", ruleImplementation)
    params.put("description", description)
    sampleCode.foreach(code => params.put("sampleCode", code))
    callTool("generate-scalafix-rule", params).map(_.mkString)
  }

  def listScalafixRules(): Future[String] = {
    val params = objectMapper.createObjectNode()
    callTool("list-scalafix-rules", params).map(_.mkString)
  }

  def runScalafixRule(
      ruleName: String,
      filePath: Option[String] = None,
  ): Future[String] = {
    val params = objectMapper.createObjectNode()
    params.put("ruleName", ruleName)
    filePath.foreach(path => params.put("fileToRunOn", path))
    callTool("run-scalafix-rule", params).map(_.mkString)
  }
}
