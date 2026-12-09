package tests

import java.nio.file.StandardCopyOption

import scala.meta.internal.metals.Buffers
import scala.meta.internal.metals.MetalsEnrichments.*

import org.eclipse.lsp4j.CreateFile
import org.eclipse.lsp4j.CreateFileOptions
import org.eclipse.lsp4j.DeleteFile
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.RenameFileOptions
import org.eclipse.lsp4j.ResourceOperation

/**
 * Client implementation of how to interpret `ResourceOperation` from LSP, used for testing purposes.
 */
class ResourceOperations(buffers: Buffers) {

  def applyResourceOperation(resourceOperation: ResourceOperation): Unit = {
    resourceOperation match {
      case operation: CreateFile =>
        createFile(operation)
      case operation: RenameFile =>
        renameFile(operation)
      case operation: DeleteFile =>
        deleteFile(operation)
      case _ =>
    }
  }

  /**
   * This method should implement how to interpret the CreateFile operation
   * there is no guarantee that is compliant with the LSP specs
   * @param operation CreateFile operation
   */
  def createFile(operation: CreateFile): Unit = {
    val uri = operation.getUri
    val options: Option[CreateFileOptions] = Option(operation.getOptions)

    val overwrite =
      options.flatMap(opt => Option(opt.getOverwrite)).exists(_.booleanValue)
    val ignoreIfExists =
      options
        .flatMap(opt => Option(opt.getIgnoreIfExists))
        .exists(_.booleanValue)

    val path = uri.toAbsolutePath
    val fileExists = path.exists

    buffers.put(path, "")
    if (fileExists && !ignoreIfExists && overwrite) {
      path.writeText("")
    } else if (!fileExists) {
      path.touch()
    }

  }

  def renameFile(operation: RenameFile): Unit = {
    val oldUri = operation.getOldUri
    val newUri = operation.getNewUri
    val options: Option[RenameFileOptions] = Option(operation.getOptions)

    val overwrite =
      options.flatMap(opt => Option(opt.getOverwrite)).exists(_.booleanValue)
    val ignoreIfExists =
      options
        .flatMap(opt => Option(opt.getIgnoreIfExists))
        .exists(_.booleanValue)

    val oldPath = oldUri.toAbsolutePath
    val newPath = newUri.toAbsolutePath
    val fileExists = newPath.exists

    val oldContents = buffers.get(oldPath)
    oldContents.foreach { old =>
      buffers.remove(oldPath)
      buffers.put(newPath, old)
    }

    if (fileExists && !ignoreIfExists && overwrite) {
      oldPath.move(newPath, Some(StandardCopyOption.REPLACE_EXISTING))
    } else {
      oldPath.move(newPath, None)
    }
  }

  /**
   * This method definitely doesn't follow the DeleteFile operations' specs
   * not taking into account the DeleteFileOptions
   */
  def deleteFile(operation: DeleteFile): Unit = {
    val uri = operation.getUri
    val path = uri.toAbsolutePath
    path.delete()
    buffers.remove(path)
  }

}
