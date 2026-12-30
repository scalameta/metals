package scala.meta.internal.kpc

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.util.PsiTreeUtil
import org.eclipse.lsp4j
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression

/** Elements at an offset of a Kotlin file, and their LSP positions. */
private[kpc] object KtPsi {

  def referenceAt(
      file: KtFile,
      offset: Int
  ): Option[KtNameReferenceExpression] = {
    // At the end of a name the caret is after its last character.
    List(offset, offset - 1)
      .filter(_ >= 0)
      .flatMap(at => Option(file.findElementAt(at)))
      .flatMap(e =>
        Option(
          PsiTreeUtil
            .getParentOfType(e, classOf[KtNameReferenceExpression], false)
        )
      )
      .headOption
  }

  def declarationAt(file: KtFile, offset: Int): Option[KtDeclaration] =
    Option(file.findElementAt(offset)).flatMap { leaf =>
      Option(PsiTreeUtil.getParentOfType(leaf, classOf[KtDeclaration], false))
        .collect {
          case decl: PsiNameIdentifierOwner
              if Option(decl.getNameIdentifier).contains(leaf) =>
            decl.asInstanceOf[KtDeclaration]
        }
    }

  def range(text: String, r: TextRange): lsp4j.Range =
    new lsp4j.Range(
      position(text, r.getStartOffset),
      position(text, r.getEndOffset)
    )

  def position(text: String, offset: Int): lsp4j.Position = {
    val before = text.substring(0, math.min(offset, text.length))
    val line = before.count(_ == '\n')
    new lsp4j.Position(line, before.length - (before.lastIndexOf('\n') + 1))
  }
}
