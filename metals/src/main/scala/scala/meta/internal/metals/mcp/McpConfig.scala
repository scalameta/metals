package scala.meta.internal.metals.mcp

import scala.util.Failure
import scala.util.Success
import scala.util.Try

import scala.meta.internal.metals.JsonParser.getObjectOption
import scala.meta.internal.metals.JsonParser.getStringOption
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.io.AbsolutePath

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser

object McpConfig {
  val gson: Gson = new GsonBuilder()
    .setPrettyPrinting()
    .create()

  private val oldEndpoint = "/sse"

  def writeConfig(
      port: Int,
      projectName: String,
      projectPath: AbsolutePath,
      client: Client = CursorEditor,
      activeClientExtensionIds: Set[String],
  ): Unit = {
    val (configFile, _) = resolveConfigFile(projectPath, client)
    val serverName = client.projectName(projectName)

    // Read existing config if it exists
    val config = if (configFile.exists) configFile.readText else ""
    val newConfig = client.configFormat match {
      case ClientConfigFormat.Json =>
        val configInput = if (config.trim.isEmpty) "{ }" else config
        createConfig(configInput, port, serverName, client)

      case ClientConfigFormat.Toml =>
        McpTomlConfig.upsertServer(
          config,
          client.serverField,
          serverName,
          mcpUrl(port),
        )
    }
    configFile.writeText(newConfig)
    client.extraExtensions
      .collect { case (id, ext) if activeClientExtensionIds(id) => ext }
      .foreach { ext =>
        writeConfig(
          port,
          projectName,
          projectPath,
          ext,
          activeClientExtensionIds,
        )
      }
  }

  /**
   * Resolves the config file for a client.
   * - Returns the first existing file from client.fileNames
   * - If none exist, uses the last fileNames entry as the default for creation
   */
  private def resolveConfigFile(
      projectPath: AbsolutePath,
      client: Client,
  ): (AbsolutePath, String) = {
    val files = client.fileNames.map { name =>
      projectPath.resolve(s"${client.settingsPath}$name") -> name
    }

    // Find first existing file, or use last one as default
    files.find { case (file, _) => file.exists }.getOrElse(files.last)
  }

  def deleteConfig(
      projectPath: AbsolutePath,
      projectName: String,
      client: Client,
  ): Unit = {
    // Check all possible config files for this client
    val configFiles = client.fileNames
      .map { name =>
        projectPath.resolve(s"${client.settingsPath}$name")
      }
      .filter(_.exists)

    configFiles.foreach { configFile =>
      val configContent = configFile.readText

      client.configFormat match {
        case ClientConfigFormat.Json =>
          val updatedConfig =
            removeMetalsEntry(configContent, projectName, client)

          updatedConfig match {
            case Failure(exception) =>
              scribe.error(s"Error removing metals entry: $exception")
            case Success(value) =>
              if (isConfigEmpty(value, client)) {
                configFile.delete()
              } else {
                configFile.writeText(gson.toJson(value))
              }
          }

        case ClientConfigFormat.Toml =>
          val updatedConfig = McpTomlConfig.removeServer(
            configContent,
            client.serverField,
            client.projectName(projectName),
          )

          if (updatedConfig.trim.isEmpty) configFile.delete()
          else configFile.writeText(updatedConfig)
      }
    }
  }

  /**
   * Check if the config contains the old /sse endpoint for the given project
   * and rewrite it to use the new /mcp endpoint if needed.
   */
  def rewriteOldEndpointIfNeeded(
      projectPath: AbsolutePath,
      projectName: String,
      client: Client,
      port: Int,
  ): Unit = {
    val (configFile, _) = resolveConfigFile(projectPath, client)
    if (configFile.exists && client.configFormat == ClientConfigFormat.Json) {
      val configContent = configFile.readText
      rewriteOldEndpoint(configContent, projectName, client, port) match {
        case Some(newContent) =>
          configFile.writeText(newContent)
        case None =>
      }
    }
  }

  /**
   * If the config contains the old /sse endpoint for metals, rewrite it to use /mcp.
   * Returns Some(newConfig) if rewriting was needed, None otherwise.
   */
  def rewriteOldEndpoint(
      configInput: String,
      projectName: String,
      client: Client,
      port: Int,
  ): Option[String] = {
    Try {
      val config = JsonParser.parseString(configInput).getAsJsonObject()
      val serverEntry = client.projectName(projectName)

      if (config.has(client.serverField)) {
        val mcpServers = config.getAsJsonObject(client.serverField)
        if (mcpServers.has(serverEntry)) {
          val serverConfig = mcpServers.getAsJsonObject(serverEntry)
          val url = serverConfig.get("url").getAsString
          if (url.endsWith(oldEndpoint)) {
            val newConfig = createConfig(configInput, port, serverEntry, client)
            Some(newConfig)
          } else None
        } else None
      } else None
    }.toOption.flatten
  }

  private def removeMetalsEntry(
      configInput: String,
      projectName: String,
      client: Client,
  ): Try[JsonObject] = {
    Try {
      val config = JsonParser.parseString(configInput).getAsJsonObject

      if (config.has(client.serverField)) {
        val mcpServers = config.getAsJsonObject(client.serverField)
        val metalsKey = client.projectName(projectName)

        if (mcpServers.has(metalsKey)) {
          mcpServers.remove(metalsKey)
        }

        if (mcpServers.size() == 0) {
          config.remove(client.serverField)
        }
      }

      config
    }
  }

  private def isConfigEmpty(config: JsonObject, client: Client): Boolean = {
    Try {
      config.size() == 0 ||
      (config.has(client.serverField) && config
        .getAsJsonObject(client.serverField)
        .size() == 0 && config.size() <= client.rootProperties.size + 1) ||
      (!config
        .has(client.serverField) && config.size() <= client.rootProperties.size)
    }.getOrElse(false)
  }

  def createConfig(
      inputConfig: String,
      port: Int,
      serverEntry: String,
      editor: Client = CursorEditor,
  ): String = {
    val config = JsonParser.parseString(inputConfig).getAsJsonObject

    // Add root-level properties (e.g., $schema)
    editor.rootProperties.foreach { case (key, value) =>
      config.addProperty(key, value)
    }

    // Get or create mcpServers object
    val mcpServers = if (config.has(editor.serverField)) {
      config.getAsJsonObject(editor.serverField)
    } else {
      val newMcpServers = new JsonObject()
      config.add(editor.serverField, newMcpServers)
      newMcpServers
    }

    // Add or update the server config
    val serverConfig = new JsonObject()
    serverConfig.addProperty(
      "url",
      mcpUrl(port),
    )
    editor.additionalProperties.foreach { case (key, value) =>
      value match {
        case v: String => serverConfig.addProperty(key, v)
        case v: Boolean => serverConfig.addProperty(key, v)
        case v: Number => serverConfig.addProperty(key, v)
      }
    }
    mcpServers.add(serverEntry, serverConfig)
    gson.toJson(config)
  }

  def readPort(
      projectPath: AbsolutePath,
      projectName: String,
      editor: Client,
  ): Option[Int] = {
    val (configFile, _) = resolveConfigFile(projectPath, editor)
    if (configFile.exists)
      getPort(configFile.readText, projectName, editor)
    else None
  }

  def getPort(
      configInput: String,
      projectName: String,
      editor: Client = CursorEditor,
  ): Option[Int] = {
    editor.configFormat match {
      case ClientConfigFormat.Json =>
        for {
          config <- Try(
            JsonParser.parseString(configInput).getAsJsonObject()
          ).toOption
          mcpServers <- config.getObjectOption(editor.serverField)
          serverConfig <- mcpServers.getObjectOption(
            editor.projectName(projectName)
          )
          url <- serverConfig.getStringOption("url")
          // Handle both new /mcp and old /sse endpoints
          normalizedUrl = url
            .stripSuffix(MetalsMcpServer.mcpEndpoint)
            .stripSuffix(oldEndpoint)
          port <- Try(normalizedUrl.split(":").last.toInt).toOption
        } yield port

      case ClientConfigFormat.Toml =>
        McpTomlConfig.readPort(
          input = configInput,
          tableName = editor.serverField,
          serverName = editor.projectName(projectName),
        )
    }
  }

  private def mcpUrl(port: Int): String =
    s"http://localhost:$port${MetalsMcpServer.mcpEndpoint}"

}

sealed trait ClientConfigFormat

object ClientConfigFormat {
  case object Json extends ClientConfigFormat
  case object Toml extends ClientConfigFormat
}

case class Client(
    names: List[String],
    settingsPath: String,
    serverField: String,
    additionalProperties: List[(String, Any)],
    serverEntry: Option[String] = None,
    fileNames: List[String] = List("mcp.json"),
    shouldCleanUpServerEntry: Boolean = false,
    extraExtensions: Map[String, Client] = Map.empty,
    rootProperties: List[(String, String)] = Nil,
    configFormat: ClientConfigFormat = ClientConfigFormat.Json,
) {
  def projectName(project: String): String =
    serverEntry.getOrElse(s"$project-metals")
}

object VSCodeEditor
    extends Client(
      names = List(
        "Visual Studio Code", "Visual Studio Code - Insiders", "VSCodium",
        "vscode", "VSCodium - Insiders",
      ),
      settingsPath = ".vscode/",
      serverField = "servers",
      additionalProperties = List(
        "type" -> "http"
      ),
      extraExtensions = Map("kilocode.kilo-code" -> KiloCodeEditor),
    )

object KiloCodeEditor
    extends Client(
      names = List(
        "Kilo",
        "kilo",
      ),
      settingsPath = ".kilo/",
      fileNames = List("kilo.json"),

      serverField = "mcp",
      additionalProperties = List(
        "type" -> "remote"
      ),
      rootProperties = List("$schema" -> "https://app.kilo.ai/config.json"),
    )

object CursorEditor
    extends Client(
      names = List("Cursor", "cursor"),
      settingsPath = ".cursor/",
      serverField = "mcpServers",
      additionalProperties = Nil,
      shouldCleanUpServerEntry = true,
    )

object Claude
    extends Client(
      names = List("claude", "Claude Code", "claude-code"),
      settingsPath = "./",
      serverField = "mcpServers",
      additionalProperties = List(
        "type" -> "http"
      ),
      serverEntry = Some("metals"),
      fileNames = List(".mcp.json"),
    )

object Codex
    extends Client(
      names = List("codex", "Codex", "codex-cli"),
      serverField = "mcp_servers",
      additionalProperties = Nil,
      serverEntry = Some("metals"),
      settingsPath = ".codex/",
      fileNames = List("config.toml"),
      configFormat = ClientConfigFormat.Toml,
    )

object OpenCode
    extends Client(
      names = List("opencode", "OpenCode"),
      settingsPath = "./",
      serverField = "mcp",
      additionalProperties = List(
        "type" -> "remote",
        "enabled" -> true,
      ),
      serverEntry = Some("metals-lsp"),
      fileNames = List("opencode.json", "opencode.jsonc"),
      rootProperties = List("$schema" -> "https://opencode.ai/config.json"),
    )

object NoClient
    extends Client(
      names = Nil,
      settingsPath = ".metals/",
      serverField = "servers",
      additionalProperties = Nil,
    )

object Client {
  val allClients: List[Client] =
    List(VSCodeEditor, KiloCodeEditor, CursorEditor, Claude, Codex, OpenCode)
}
