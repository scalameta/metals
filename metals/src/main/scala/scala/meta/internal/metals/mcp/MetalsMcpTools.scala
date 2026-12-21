package scala.meta.internal.metals.mcp

import java.nio.file.Path
import java.time.Duration
import java.util.Arrays
import java.util.List as JList
import java.util.Map as JMap
import java.util.function.BiFunction

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.reflect.ClassTag
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

import scala.meta.internal.bsp.BuildChange
import scala.meta.internal.metals.BuildTargets
import scala.meta.internal.metals.Cancelable
import scala.meta.internal.metals.ConnectionProvider
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.internal.metals.MutableCancelable
import scala.meta.internal.metals.TaskProgress
import scala.meta.internal.metals.doctor.Doctor
import scala.meta.internal.metals.mcp.McpDependencyFinder.FindDepKey
import scala.meta.internal.metals.mcp.McpPrinter.*
import scala.meta.internal.metals.mcp.McpQueryEngine
import scala.meta.internal.metals.mcp.SymbolType
import scala.meta.io.AbsolutePath

import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper
import io.modelcontextprotocol.server.McpAsyncServerExchange
import io.modelcontextprotocol.server.McpServerFeatures.AsyncToolSpecification
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest
import io.modelcontextprotocol.spec.McpSchema.CallToolResult
import io.modelcontextprotocol.spec.McpSchema.Content
import io.modelcontextprotocol.spec.McpSchema.ProgressNotification
import io.modelcontextprotocol.spec.McpSchema.TextContent
import io.modelcontextprotocol.spec.McpSchema.Tool
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper

/**
 * Shared trait for MCP server implementations.
 * Contains all tool creation methods and helpers that are common
 * between HTTP and stdio transport implementations.
 */
trait MetalsMcpTools extends Cancelable {

  // Abstract dependencies - concrete classes must provide these
  protected def queryEngine: McpQueryEngine
  protected def projectPath: AbsolutePath
  protected def compiler: McpCompiler
  protected def focusedDocument: () => Option[AbsolutePath]
  protected def buildTargets: BuildTargets
  protected def mcpTestRunner: McpTestRunner
  protected def clientName: String
  protected def projectName: String
  protected def connectionProvider: ConnectionProvider
  protected def dependencyFinder: McpDependencyFinder
  protected def scalafmtRunner: ScalafmtRunner
  protected def scalafixLlmRuleProvider: ScalafixLlmRuleProvider
  protected def indexingPromise: Promise[Unit]
  protected def doctor: Doctor
  protected def ec: ExecutionContext
  protected given ExecutionContext = ec

  // Shared mutable state
  protected val cancelable = new MutableCancelable()

  // Shared fields - lazy because clientName is provided by subclass constructor
  protected lazy val client: Client =
    Client.allClients.find(_.names.contains(clientName)).getOrElse(NoClient)

  protected val objectMapper: JsonMapper = JsonMapper.builder().build()

  protected val jsonMapper = new JacksonMcpJsonMapper(objectMapper)

  protected def createContent(text: String): JList[Content] = {
    Arrays.asList(TextContent.builder(text).build())
  }

  // Abstract - each transport implements differently
  def run(): Unit

  // Default implementation - can be overridden for additional cleanup
  override def cancel(): Unit = cancelable.cancel()

  // Tool creation methods
  protected def importBuildTool(): AsyncToolSpecification = {
    val schema = """{"type": "object", "properties": { }}"""
    val tool = Tool
      .builder("import-build", jsonMapper, schema)
      .description(
        "Import the build to IDE. Should be performed after any build changes, e.g. adding dependencies or any changes in build.sbt."
      )
      .build()

    new AsyncToolSpecification(
      tool,
      withErrorHandling { (_, _) =>
        val importLog = BuildImportLog.forWorkspace(projectPath)
        val logMark = importLog.mark()
        def buildOutput(): String =
          importLog
            .outputSince(logMark, BuildImportLog.MaxReportedLines)
            .map(out => s"\n\nBuild output (from metals.log):\n$out")
            .getOrElse("")
        connectionProvider
          .slowConnectToBuildServer(forceImport = true, TaskProgress.empty)
          .map {
            case BuildChange.None => successResult("No changes detected")
            case BuildChange.Reconnected =>
              successResult("Reconnected to build server")
            case BuildChange.Reloaded => successResult("Build reloaded")
            case BuildChange.Failed =>
              errorResult(s"Failed to reimport build.${buildOutput()}")
            case BuildChange.Cancelled =>
              errorResult(s"Reimport cancelled by the user.${buildOutput()}")
          }
          .toMono
      },
    )

  }

  protected def createCompileTool(): AsyncToolSpecification = {
    val schema = """{"type": "object", "properties": { }}"""
    val tool = Tool
      .builder("compile-full", jsonMapper, schema)
      .description("Compile the whole Scala project")
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, _) =>
        compiler.compileAll().map(toolResult).toMono
      },
    )
  }

  protected def createFileCompileTool(): AsyncToolSpecification = {
    val schema =
      """|{
         |  "type": "object",
         |  "properties": {
         |    "fileInFocus": {
         |      "type": "string",
         |      "description": "The file to compile, if empty we will try to detect file in focus. Will return errors in the file focused file, if any. If no errors in the file, it will return errors in the module the file belongs to, if any."
         |    }
         |  }
         |}""".stripMargin
    val tool = Tool
      .builder("compile-file", jsonMapper, schema)
      .description("Compile a chosen Scala file")
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        compiler.compileFile(arguments.getFileInFocus).map(toolResult).toMono
      },
    )
  }

  protected def createCompileModuleTool(): AsyncToolSpecification = {
    val schema =
      """|{
         |  "type": "object",
         |  "properties": {
         |    "module": {
         |      "type": "string",
         |      "description": "The module's (build target's) name to compile"
         |    }
         |  },
         |  "required": ["module"]
         |}""".stripMargin
    val tool = Tool
      .builder("compile-module", jsonMapper, schema)
      .description("Compile a chosen Scala module")
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        compiler
          .compileModule(arguments.getAs[String]("module"))
          .map(toolResult)
          .toMono
      },
    )
  }

  protected def createTestTool(): AsyncToolSpecification = {
    val schema =
      """|{
         |  "type": "object",
         |  "properties": {
         |    "testFile": {
         |      "type": "string",
         |      "description": "The file containing the test suite, if empty we will try to detect it"
         |    },
         |    "testClass": {
         |      "type": "string",
         |      "description": "Fully qualified name of the test class to run"
         |    },
         |    "testName": {
         |      "type": "string",
         |      "description": "Name of the specific test to run within the test class, if empty runs all tests in the class"
         |    },
         |    "verbose": {
         |      "type": "boolean",
         |      "description": "Print all output from the test suite, otherwise prints only errors and summary",
         |      "default": false
         |    }
         |  },
         |  "required": ["testClass"]
         |}""".stripMargin
    val tool = Tool
      .builder("test", jsonMapper, schema)
      .description(
        """|Run Scala test suite. Execute specific test classes and individual test methods.
           |Supports verbose output and can run tests from any testing
           |framework (ScalaTest, MUnit, etc.)""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        val testClass = arguments.getAs[String]("testClass")
        val optPath = arguments
          .getOptAs[String]("testFile")
          .map(path => AbsolutePath(Path.of(path))(using projectPath))
        val testName = arguments.getOptAs[String]("testName")
        val printOnlyErrorsAndSummary = arguments
          .getOptAs[Boolean]("verbose")
          .getOrElse(false)
        val result = mcpTestRunner.runTests(
          testClass,
          optPath,
          testName,
          printOnlyErrorsAndSummary,
        )
        (result match {
          case Right(value) => value.map(successResult)
          case Left(error) => Future.successful(errorResult(s"Error: $error"))
        }).toMono
      },
    )
  }

  protected def createGlobSearchTool(): AsyncToolSpecification = {
    val schema = """
      {
        "type": "object",
        "properties": {
          "query": {
            "type": "string",
            "description": "A single unqualified name, e.g. `Probe`, not `com.example.Probe`. Wildcards match literally."
          }
        },
        "required": ["query"]
      }
    """
    val tool = Tool
      .builder("glob-search", jsonMapper, schema)
      .description(
        """|Search symbols by name across all modules and their dependency classpaths.
           |Matches the last part of a fully qualified name at name boundaries, ignoring
           |case, so `idWordProbe` does not find `MidWordProbe`.
           |Use `inspect` for details of a result.""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        val query = arguments.getAs[String]("query")
        queryEngine
          .globSearch(query, Set.empty)
          .map(result => successResult(result.show))
          .toMono
      },
    )
  }

  protected def createTypedGlobSearchTool(): AsyncToolSpecification = {
    val schema = """
      {
        "type": "object",
        "properties": {
          "query": {
            "type": "string",
            "description": "A single unqualified name, e.g. `Probe`, not `com.example.Probe`. Wildcards match literally."
          },
          "symbolType": {
            "type": "array",
            "items": {
              "type": "string",
              "enum": ["package", "class", "object", "function", "method", "trait"]
            },
            "description": "Symbol kinds to include in the results."
          }
        },
        "required": ["query", "symbolType"]
      }
    """
    val tool = Tool
      .builder("typed-glob-search", jsonMapper, schema)
      .description(
        """|Same as `glob-search`, restricted to the given symbol kinds. Note that packages are
           |returned only when `package` is among them.""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        val query = arguments.getAs[String]("query")
        val symbolTypes = arguments.getAsList[String]("symbolType")

        val invalidSymbols =
          symbolTypes.filterNot(s => SymbolType.values.exists(_.name == s))
        if (invalidSymbols.nonEmpty) {
          val validTypes = SymbolType.values.map(_.name).mkString(", ")
          throw new InvalidSymbolTypeException(invalidSymbols.toSeq, validTypes)
        }

        val symbolTypesSet =
          symbolTypes.flatMap(s => SymbolType.values.find(_.name == s)).toSet

        queryEngine
          .globSearch(query, symbolTypesSet)
          .map(result => successResult(result.show))
          .toMono
      },
    )
  }

  protected def createInspectTool(): AsyncToolSpecification = {
    val schema = """
      {
        "type": "object",
        "properties": {
          "fqcn": {
            "type": "string",
            "description": "Fully qualified name of the symbol to inspect"
          },
          "fileInFocus": {
            "type": "string",
            "description": "The current file in focus for context. If not provided, will use first available build target."
          },
          "module": {
            "type": "string",
            "description": "Explicit module (build target) name to use for context, e.g. 'core', 'services'. Takes precedence over fileInFocus."
          },
          "searchAllTargets": {
            "type": "boolean",
            "description": "If true, search all build targets and combine results. Useful for understanding cross-module visibility of project symbols.",
            "default": false
          }
        },
        "required": ["fqcn"]
      }
    """
    val tool = Tool
      .builder("inspect", jsonMapper, schema)
      .description(
        """|Inspect a chosen Scala symbol.
           |For packages, objects and traits returns list of members.
           |For classes returns list of members and constructors.
           |For methods returns signatures of all overloaded methods.
           |
           |When no fileInFocus is provided, automatically uses the first available
           |build target. Use searchAllTargets=true for comprehensive cross-module inspection.
           |Use 'module' to explicitly specify which build target to use.""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        val fqcn = arguments.getFqcn
        val pathOpt = arguments.getFileInFocusOpt
        val moduleOpt = arguments.getOptNoEmptyString("module")
        val searchAllTargets = arguments
          .getOptAs[Boolean]("searchAllTargets")
          .getOrElse(false)
        queryEngine
          .inspect(fqcn, pathOpt, moduleOpt, searchAllTargets)
          .map(result =>
            textResult(result.show, isError = result.results.isEmpty)
          )
          .toMono
      },
    )
  }

  protected def createGetDocsTool(): AsyncToolSpecification = {
    val schema = """
      {
        "type": "object",
        "properties": {
          "fqcn": {
            "type": "string",
            "description": "Fully qualified name of the symbol to get documentation for"
          },
          "fileInFocus": {
            "type": "string",
            "description": "The current file in focus for context. If not provided, will use first available build target."
          },
          "module": {
            "type": "string",
            "description": "Explicit module (build target) name to use for context, e.g. 'core', 'services'. Takes precedence over fileInFocus."
          }
        },
        "required": ["fqcn"]
      }
    """
    val tool = Tool
      .builder("get-docs", jsonMapper, schema)
      .description(
        """|Get documentation for a chosen Scala symbol. Retrieves ScalaDoc comments,
           |parameter descriptions, return types, and usage examples for classes, methods,
           |functions, and other symbols using their fully qualified name.
           |
           |When no fileInFocus is provided, automatically uses the first available
           |build target for context, making this tool usable from MCP clients
           |without editor integration.""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        val fqcn = arguments.getFqcn
        val pathOpt = arguments.getFileInFocusOpt
        val moduleOpt = arguments.getOptNoEmptyString("module")
        Future {
          toolResult(
            queryEngine
              .getDocumentation(fqcn, pathOpt, moduleOpt)
              .map(_.show)
              .toRight("Error: Symbol not found")
          )
        }.toMono
      },
    )
  }

  protected def createGetUsagesTool(): AsyncToolSpecification = {
    val schema = """
      {
        "type": "object",
        "properties": {
          "fqcn": {
            "type": "string",
            "description": "Fully qualified name of the symbol to get usages for"
          },
          "fileInFocus": {
            "type": "string",
            "description": "The current file in focus for context. If not provided, will use first available build target."
          },
          "module": {
            "type": "string",
            "description": "Explicit module (build target) name to use for context, e.g. 'core', 'services'. Takes precedence over fileInFocus."
          }
        },
        "required": ["fqcn"]
      }
    """
    val tool = Tool
      .builder("get-usages", jsonMapper, schema)
      .description(
        """|Get usages for a chosen Scala symbol. Find all references and usages of classes,
           |methods, variables, and other symbols across the entire project. Returns precise
           |locations with file paths and line numbers for refactoring and code analysis.
           |
           |When no fileInFocus is provided, automatically uses the first available
           |build target for context, making this tool usable from MCP clients
           |without editor integration.""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        val fqcn = arguments.getFqcn
        val pathOpt = arguments.getFileInFocusOpt
        val moduleOpt = arguments.getOptNoEmptyString("module")
        Future {
          val result = queryEngine.getUsages(fqcn, pathOpt, moduleOpt)
          successResult(result.show(projectPath))
        }.toMono
      },
    )
  }

  protected def createFindDepTool(): AsyncToolSpecification = {
    val schema =
      """{
        |  "type": "object",
        |  "properties": {
        |    "organization": {
        |      "type": "string",
        |      "description": "Organization to search for or its prefix when name and version are not specified. for example 'org.scalamet'"
        |    },
        |    "name": {
        |      "type": "string",
        |      "description": "Dependency name to search for or its prefix when version is not specified, for example 'scalameta_2.13' or 'scalam'. Needs organization to be specified."
        |    },
        |    "version": {
        |      "type": "string",
        |      "description": "Version to search for or its prefix, for example '0.1.0' or '0.1'. Needs name and organization to be specified."
        |    },
        |    "fileInFocus": {
        |      "type": "string",
        |      "description": "The current file in focus for context, if empty we will try to detect it"
        |    }
        |  },
        |  "required": ["organization"]
        |}
        |""".stripMargin
    val tool = Tool
      .builder("find-dep", jsonMapper, schema)
      .description(
        """|Find a dependency using coursier, optionally specify organization, name, and version.
           |It will try to return completions for the dependency string.
           |At a minimum you should specify the dependency organization. When only organization is
           |specified, it will return all organizations with the specified prefix. If name is additionally
           |specified, it will return all names with the specified prefix in the organization. If version is additionally
           |specified, it will return all versions with the specified prefix in the organization and name.
           |""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withErrorHandling { (_, arguments) =>
        val message = dependencyFinder.find(
          organization = arguments.getOptNoEmptyString(FindDepKey.organization),
          name = arguments.getOptNoEmptyString(FindDepKey.name),
          version = arguments.getOptNoEmptyString(FindDepKey.version),
          fileInFocus = arguments.getFileInFocusOpt,
        )
        Mono.just(successResult(message))
      },
    )
  }

  protected def createListModulesTool(): AsyncToolSpecification = {
    val schema =
      """{
        |  "type": "object",
        |  "properties": { }
        |} 
        |""".stripMargin
    val tool = Tool
      .builder("list-modules", jsonMapper, schema)
      .description(
        "Return the list of modules (build targets) available in the project."
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, _) =>
        Future {
          val modules =
            buildTargets.allBuildTargetIds.flatMap(
              buildTargets.jvmTarget(_).map(_.displayName)
            )
          successResult(
            if (modules.isEmpty)
              "No modules (build targets) found, try running `import-build`."
            else
              s"Available modules (build targets):${modules.map(module => s"\n- $module").mkString}"
          )
        }.toMono
      },
    )
  }

  protected def createFormatTool(): AsyncToolSpecification = {
    val schema =
      """|{
         |  "type": "object",
         |  "properties": {
         |    "files": {
         |      "type": "array",
         |      "items": { "type": "string" },
         |      "description": "Scala files to format, absolute or relative to the project root. Use this after changing several files."
         |    },
         |    "all": {
         |      "type": "boolean",
         |      "description": "Format every Scala source discovered by Scalafmt from the project root."
         |    }
         |  }
         |}""".stripMargin
    val tool = Tool
      .builder("format-file", jsonMapper, schema)
      .description(
        """|Format saved Scala files using the project's Scalafmt configuration.
           |Use `files` for explicit paths or `all` for the whole workspace.""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withErrorHandling { (_, arguments) =>
        val filesSelected =
          Option(arguments.get("files")).map(_ =>
            arguments.getAsList[String]("files")
          )
        val allSelected =
          arguments.getOptAs[Boolean]("all").contains(true)

        val selection: Either[String, List[String]] =
          (filesSelected, allSelected) match {
            case (Some(files), false)
                if files.isEmpty || files.exists(_.isEmpty) =>
              Left("Error: `files` must contain at least one non-empty path.")
            case (Some(files), false) =>
              val missing = files.filterNot(file =>
                AbsolutePath(Path.of(file))(using projectPath).exists
              )
              Either.cond(
                missing.isEmpty,
                files,
                s"Error: files not found: ${missing.mkString(", ")}",
              )
            case (Some(_), true) =>
              Left("Error: set only one of `files` or `all`.")
            case (None, true) => Right(List("."))
            case (None, false) => Left("Error: set either `files` or `all`.")
          }

        (selection match {
          case Left(error) => Future.successful(errorResult(error))
          case Right(formatArguments) =>
            val formatting =
              if (allSelected) scalafmtRunner.formatAll()
              else scalafmtRunner.format(formatArguments)
            formatting.map {
              case Right(()) =>
                successResult("Scalafmt completed successfully.")
              case Left(message) => errorResult(s"Scalafmt failed:\n$message")
            }
        }).toMono
      },
    )
  }

  protected def createGenerateScalafixRuleTool(): AsyncToolSpecification = {
    val schema =
      """{
        |  "type": "object",
        |  "properties": {
        |    "ruleImplementation": {
        |      "type": "string",
        |      "description": "The implementation of the scalafix rule to run, this should contain the actual scalafix rule implementation."
        |    },
        |    "description": {
        |      "type": "string",
        |      "description": "The description of the scalafix rule to run for later MCP invocations."
        |    },
        |    "targets": {
        |      "type": "array",
        |      "items": {
        |        "type": "string"
        |      },
        |      "description": "The targets to run the rule on, if empty will run on the last focused target"
        |    },
        |    "sampleCode": {
        |      "type": "string",
        |      "description": "Sample code that we are trying to match in the rule, if nothing was matched an error will be returned with the structure of this sample."
        |    },
        |    "fileToRunOn": {
        |      "type": "string",
        |      "description": "File to run it all, if empty will run on all files in given targets"
        |    }
        |  },
        |  "required": ["description", "ruleImplementation"]
        |} 
        |""".stripMargin
    val tool = Tool
      .builder("generate-scalafix-rule", jsonMapper, schema)
      .description(
        """|Generate a scalafix rule and run it on the current project.
           |
           |Use this tool whenever you want to migrate a particular code pattern inside the entire codebase.
           |This might include fixing code smells, refactorings or migrating between versions of Scala or a particular library.
           |The generated rule will be created in .metals/rules directory and can be later invoked using the `run-scalafix-rule` tool.
           |When a rule with the same name already exists, it will be overwritten. This is useful if you want to update
           |the rule implementation.
           |""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withErrorHandling { (_, arguments) =>
        import scala.meta.*
        val ruleImplementation = arguments.getAs[String]("ruleImplementation")
        val description = arguments.getAs[String]("description")
        val sampleCode = arguments.getOptAs[String]("sampleCode")
        def helper = {
          sampleCode match {
            case Some(value) =>
              value.parse[Stat] match {
                case Parsed.Success(value) => value.structure
                case Parsed.Error(_, _, _) =>
                  "Provide a valid sample code to get a better error message"
              }
            case None => "Provide a sample code to get a better error message"
          }
        }
        def errorMessage(exception: String) = {
          s"Error: ${exception}\nSample code structure: ${helper}"
        }
        val runOn = arguments.getPathOpt("fileToRunOn")
        val modules =
          arguments
            .getOptAs[JList[String]]("targets")
            .map(_.asScala.toList)
            .getOrElse(Nil) match {
            case Nil =>
              val targetFile = runOn.orElse(focusedDocument())
              targetFile
                .flatMap(
                  buildTargets
                    .inverseSources(_)
                    .flatMap(buildTargets.scalaTarget(_))
                    .map(_.displayName)
                )
                .toList
            case targets => targets
          }
        val resultingFuture =
          scalafixLlmRuleProvider.runOnAllTargets(
            ruleImplementation,
            description,
            modules,
            runOn.toList,
          )
        resultingFuture.map {
          case Right(res) =>
            successResult(
              s"Created and ran Scalafix rule ${res.ruleName} successfully"
            )
          case Left(error) => errorResult(errorMessage(error))
        }.toMono
      },
    )
  }

  protected def createRunScalafixRuleTool(): AsyncToolSpecification = {
    val schema =
      """{
        |  "type": "object",
        |  "properties": {
        |    "ruleName": {
        |      "type": "string",
        |      "description": "The name of the scalafix rule to run. Should be one of the rules from the list-scalafix-rules tool output."
        |    },
        |    "fileToRunOn": {
        |      "type": "string",
        |      "description": "File to run it all, if empty will run on all files"
        |    }
        |  },
        |  "required": ["ruleName"]
        |} 
        |""".stripMargin
    val tool = Tool
      .builder("run-scalafix-rule", jsonMapper, schema)
      .description(
        "Run a specific previously existing Scalafix rule (from curated rules or previously created rules) on the focused file or all files"
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withErrorHandling { (_, arguments) =>
        val ruleName = arguments.getAs[String]("ruleName")
        val path = arguments.getPathOpt("fileToRunOn")
        val runResult = path match {
          case Some(path) =>
            scalafixLlmRuleProvider.runScalafixRule(ruleName, path)
          case None =>
            scalafixLlmRuleProvider.runScalafixRuleForAllTargets(ruleName)
        }
        runResult
          .map(_ => successResult("Scalafix rule run successfully"))
          .recover { case error => errorResult(error.getMessage) }
          .toMono
      },
    )
  }

  protected def createListScalafixRulesTool(): AsyncToolSpecification = {
    val schema =
      """{
        |  "type": "object",
        |  "properties": { }
        |} 
        |""".stripMargin
    val tool = Tool
      .builder("list-scalafix-rules", jsonMapper, schema)
      .description(
        "List currently available scalafix rules from .metals/rules directory. They were previously created by the `run-scalafix-rule` tool."
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withErrorHandling { (_, _) =>
        Future {
          val allRules = ScalafixLlmRuleProvider.allRules(projectPath)
          val content =
            allRules.toList.sortBy(_._1).map { (ruleName, description) =>
              s"- $ruleName: $description"
            }
          successResult(s"Available scalafix rules:\n${content.mkString("\n")}")
        }.toMono
      },
    )
  }

  private def createGetSourceTool(): AsyncToolSpecification = {
    val schema = """
      {
        "type": "object",
        "properties": {
          "fqcn": {
            "type": "string",
            "description": "Fully qualified name of the symbol to get source for"
          },
          "fileInFocus": {
            "type": "string",
            "description": "The current file in focus for context. If not provided, will use first available build target."
          },
          "module": {
            "type": "string",
            "description": "Explicit module (build target) name to use for context, e.g. 'core', 'services'. Takes precedence over fileInFocus."
          },
          "detailed": {
            "type": "boolean",
            "description": "If true, return the full original source (bodies, scaladoc, comments). If false (default), Scala bodies become ??? and Java method/constructor bodies become empty {}."
          }
        },
        "required": ["fqcn"]
      }
    """
    val tool = Tool
      .builder("get-source", jsonMapper, schema)
      .description(
        """|Get the source file contents for a given Scala or Java symbol. Returns the full file
           |containing the symbol, allowing you to read the implementation.
           |Useful for understanding library code, inspecting dependencies, and code analysis.
           |
           |By default, method/val/var bodies are removed to reduce token usage:
           |for Scala, bodies are replaced with ???; for Java, method and
           |constructor bodies use empty blocks {}. Set detailed=true to receive the full original
           |source content.
           |
           |When no fileInFocus is provided, automatically uses the first available
           |build target for context.""".stripMargin
      )
      .build()
    new AsyncToolSpecification(
      tool,
      withImportWait { (_, arguments) =>
        val fqcn = arguments.getFqcn
        val pathOpt = arguments.getFileInFocusOpt
        val moduleOpt = arguments.getOptNoEmptyString("module")
        val detailed = arguments.getOptAs[Boolean]("detailed").getOrElse(false)
        Future {
          toolResult(
            queryEngine
              .getSource(fqcn, pathOpt, moduleOpt, detailed)
              .map { case (_, content) => content }
              .toRight(s"Error: Source not found for symbol: $fqcn")
          )
        }.toMono
      },
    )
  }

  protected def createDoctorTool(): AsyncToolSpecification = {
    val schema =
      """|{
         |  "type": "object",
         |  "properties": {
         |    "target": {
         |      "type": "string",
         |      "description": "Only report build targets (modules) whose name contains this text, in full detail even if healthy."
         |    },
         |    "include_healthy": {
         |      "type": "boolean",
         |      "description": "List the names of healthy build targets after the ones with problems. Set to false to keep the output short.",
         |      "default": true
         |    }
         |  }
         |}""".stripMargin
    val tool = Tool
      .builder()
      .name("doctor")
      .description(
        """|Diagnose the project setup. Reports the Metals and Java versions, the build tool, the build server
           |(and whether it responds), the detected build tools and their versions, the last build import
           |(status and whether the build files changed since), the build server connection state and last error,
           |the Java in use, build targets with problems and the status of compilation,
           |diagnostics, interactive features, semanticdb, debugging and java support, recommended fixes,
           |what the statuses mean, recent error reports and which tools to call next.
           |Works even when the build import failed. Use it first when the build does not work,
           |then fix the reported problems, run `import-build` and call `doctor` again to verify.""".stripMargin
      )
      .inputSchema(jsonMapper, schema)
      .build()
    new AsyncToolSpecification(
      tool,
      withErrorHandling { (_, arguments) =>
        val target = arguments.getOptNoEmptyString("target")
        val includeHealthy =
          arguments.getOptAs[Boolean]("include_healthy").getOrElse(true)
        Future(
          successResult(
            McpDoctorPrinter.print(
              doctor.buildTargetsJson(),
              target,
              includeHealthy,
              doctor.buildSetup(),
            )
          )
        ).toMono
      },
    )
  }

  protected def registerAllTools(
      asyncServer: io.modelcontextprotocol.server.McpAsyncServer
  ): Unit = {
    asyncServer.addTool(createFileCompileTool()).subscribe()
    asyncServer.addTool(createCompileModuleTool()).subscribe()
    asyncServer.addTool(createCompileTool()).subscribe()
    asyncServer.addTool(createTestTool()).subscribe()
    asyncServer.addTool(createGlobSearchTool()).subscribe()
    asyncServer.addTool(createTypedGlobSearchTool()).subscribe()
    asyncServer.addTool(createInspectTool()).subscribe()
    asyncServer.addTool(createGetDocsTool()).subscribe()
    asyncServer.addTool(createGetUsagesTool()).subscribe()
    asyncServer.addTool(importBuildTool()).subscribe()
    asyncServer.addTool(createFindDepTool()).subscribe()
    asyncServer.addTool(createListModulesTool()).subscribe()
    asyncServer.addTool(createFormatTool()).subscribe()
    asyncServer.addTool(createGenerateScalafixRuleTool()).subscribe()
    asyncServer.addTool(createRunScalafixRuleTool()).subscribe()
    asyncServer.addTool(createListScalafixRulesTool()).subscribe()
    asyncServer.addTool(createGetSourceTool()).subscribe()
    asyncServer.addTool(createDoctorTool()).subscribe()
  }

  protected def buildCapabilities()
      : io.modelcontextprotocol.spec.McpSchema.ServerCapabilities =
    io.modelcontextprotocol.spec.McpSchema.ServerCapabilities
      .builder()
      .tools(true)
      .logging()
      .build()

  // Helper methods

  /** Like `withErrorHandling`, but waits for the first build import to finish. */
  protected def withImportWait(
      f: (McpAsyncServerExchange, JMap[String, Object]) => Mono[CallToolResult]
  ): BiFunction[
    McpAsyncServerExchange,
    CallToolRequest,
    Mono[CallToolResult],
  ] = {
    val handler = withErrorHandling(f)
    (exchange, request) => {
      val runIfImported = Mono.defer[CallToolResult] { () =>
        if (indexingPromise.isCompleted) handler(exchange, request)
        else
          Mono.just(
            errorResult("No build imported yet. Run `import-build` first.")
          )
      }
      // Until the first connect finishes, its request may not be queued yet.
      val firstConnect = connectionProvider.buildServerPromise
      val runningImport: Option[Future[Any]] =
        if (indexingPromise.isCompleted) None
        else if (!firstConnect.isCompleted) Some(firstConnect.future)
        else
          connectionProvider.Connect
            .getOngoingRequest()
            .map(_.promise.future)
      runningImport match {
        case None => runIfImported
        case Some(importFuture) =>
          // The request also compiles open files after indexing.
          val importDone = Future
            .firstCompletedOf(List(indexingPromise.future, importFuture))
            .transform(_ => Success(()))
            .toMono
          val waiting = Option(request.progressToken()) match {
            case None => importDone.`then`()
            case Some(progressToken) =>
              Flux
                .interval(Duration.ZERO, importProgressInterval)
                .takeUntilOther(importDone)
                .concatMap { tick =>
                  val seconds = tick * importProgressInterval.getSeconds
                  exchange
                    .progressNotification(
                      ProgressNotification
                        .builder(progressToken, seconds.toDouble)
                        .message(
                          s"Waiting for build import to finish (${seconds}s)"
                        )
                        .build()
                    )
                    .onErrorResume(_ => Mono.empty[Void]())
                }
                .`then`()
          }
          waiting.`then`(runIfImported)
      }
    }
  }

  private val importProgressInterval = Duration.ofSeconds(5)

  private def toolResult(result: Either[String, String]): CallToolResult =
    result.fold(errorResult, successResult)

  private def successResult(text: String): CallToolResult =
    textResult(text, isError = false)

  private def errorResult(text: String): CallToolResult =
    textResult(text, isError = true)

  private def textResult(text: String, isError: Boolean): CallToolResult =
    CallToolResult
      .builder()
      .content(createContent(text))
      .isError(isError)
      .build()

  protected def withErrorHandling(
      f: (McpAsyncServerExchange, JMap[String, Object]) => Mono[CallToolResult]
  ): BiFunction[
    McpAsyncServerExchange,
    CallToolRequest,
    Mono[CallToolResult],
  ] = { (exchange, request) =>
    val arguments = request.arguments()
    def failure(e: Throwable): Mono[CallToolResult] = {
      scribe.warn(
        s"Error while processing request: ${e.getMessage}, arguments: ${arguments.toJson}, stacktrace:" +
          e.getStackTrace.mkString("\n")
      )
      Mono.just(
        errorResult(s"Error: ${e.getMessage}, arguments: ${arguments.toJson}")
      )
    }
    try {
      f(exchange, arguments).onErrorResume(failure)
    } catch {
      case NonFatal(e) => failure(e)
    }
  }

  extension [T](f: Future[T]) {
    protected def toMono: Mono[T] = Mono.fromFuture(f.asJava)
  }

  extension (arguments: java.util.Map[String, Object]) {
    def getFqcn: String =
      getAs[String]("fqcn").stripPrefix("_empty_.")

    def getAs[T](key: String): T =
      arguments.get(key) match {
        case null => throw new MissingArgumentException(key)
        case value =>
          Try(value.asInstanceOf[T]).toOption.getOrElse(
            throw new IncorrectArgumentTypeException(
              key,
              value.getClass.getName,
            )
          )
      }

    def getOptAs[T](key: String): Option[T] =
      arguments.get(key) match {
        case null => None
        case value => Try(value.asInstanceOf[T]).toOption
      }

    def getAsList[T](key: String)(using ct: ClassTag[T]): List[T] =
      try {
        arguments.get(key) match {
          case null => throw new MissingArgumentException(key)
          case value: String =>
            objectMapper
              .readValue(value, classOf[JList[T]])
              .asScala
              .toList
          case value: JList[?] =>
            value.asScala.collect { case value: T => value }.toList
        }
      } catch {
        case _: MissingArgumentException =>
          throw new MissingArgumentException(key)
        case _: Exception =>
          throw new IncorrectArgumentTypeException(
            key,
            s"Array[${ct.runtimeClass.getSimpleName}]",
          )
      }

    /**
     * Like getOptAs, but returns None if the value is an empty string (after trimming).
     */
    def getOptNoEmptyString(key: String): Option[String] =
      getOptAs[String](key).map(_.trim).filter(_.nonEmpty)

    def getPathOpt(key: String): Option[AbsolutePath] =
      getOptAs[String](key)
        .filter(_.nonEmpty)
        .map(path => AbsolutePath(Path.of(path))(using projectPath))

    def getFileInFocusOpt: Option[AbsolutePath] =
      getPathOpt("fileInFocus")
        .orElse { focusedDocument() }

    def getFileInFocus: AbsolutePath =
      getFileInFocusOpt
        .getOrElse(throw MissingFileInFocusException)

    /**
     * Serialize arguments to JSON string for error reporting.
     */
    def toJson: String = {
      objectMapper.writeValueAsString(arguments)
    }
  }
}
