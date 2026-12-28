package scala.meta.internal.parsing

import java.net.URI
import java.nio.charset.StandardCharsets
import javax.lang.model.element.Modifier
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject

import scala.collection.concurrent.TrieMap
import scala.util.control.NonFatal

import scala.meta.inputs.Input
import scala.meta.internal.jpc.JavaDiagnostics
import scala.meta.internal.jpc.Positions
import scala.meta.internal.jpc.SourceJavaFileObject
import scala.meta.internal.metals.*
import scala.meta.internal.metals.MetalsEnrichments.*
import scala.meta.io.AbsolutePath

import com.sun.source.tree.AnnotationTree
import com.sun.source.tree.BlockTree
import com.sun.source.tree.ClassTree
import com.sun.source.tree.CompilationUnitTree
import com.sun.source.tree.IdentifierTree
import com.sun.source.tree.LineMap
import com.sun.source.tree.MethodTree
import com.sun.source.tree.Tree
import com.sun.source.tree.TypeCastTree
import com.sun.source.tree.VariableTree
import com.sun.source.util.TreePathScanner
import com.sun.source.util.TreeScanner
import com.sun.tools.javac.file.JavacFileManager
import com.sun.tools.javac.parser.ParserFactory
import com.sun.tools.javac.tree.JCTree
import com.sun.tools.javac.tree.JCTree as JavacJCTree
import com.sun.tools.javac.tree.JCTree.JCClassDecl
import com.sun.tools.javac.tree.JCTree.JCMethodDecl
import com.sun.tools.javac.tree.JCTree.JCVariableDecl
import com.sun.tools.javac.tree.JCTree.Tag
import com.sun.tools.javac.util.Context
import com.sun.tools.javac.util.Log
import com.sun.tools.javac.util.Name
import com.sun.tools.javac.util.Options
import com.sun.tools.javac.util.Position as JavacPosition
import org.eclipse.lsp4j as l

class JavaTrees(buffers: Buffers) {

  private val trees = TrieMap.empty[AbsolutePath, CompilationUnitTree]

  def didClose(source: AbsolutePath): Unit = {
    val _ = trees.remove(source)
  }

  /**
   * Parses `text` without the cache, so that the offsets of the tree are known
   * to match it.
   */
  def parseSnapshot(
      source: AbsolutePath,
      text: String,
  ): Option[CompilationUnitTree] =
    parse(source, text).map(_.tree)

  /**
   * Top-level type declarations of the file, with the offsets of the whole
   * declaration (modifiers and annotations included, a leading Javadoc is not)
   * and of its header, e.g. `class Foo`.
   */
  def topLevelTypes(
      cu: CompilationUnitTree,
      text: String,
  ): List[JavaTopLevelType] = {
    val positions = new TreePositions(cu)
    val declarations =
      Option(cu.getPackage()).toList ++
        cu.getImports().asScala ++
        cu.getTypeDecls().asScala
    cu.getTypeDecls()
      .asScala
      .toList
      .collect { case cls: ClassTree =>
        val start = positions.startPos(cls)
        val previousEnd = declarations.iterator
          .map(positions.endPos)
          .filter(_ <= start)
          .maxOption
          .getOrElse(0)
        val end = positions.endPos(cls)
        // annotations are part of the modifiers, so the name is searched after them
        val modifiersEnd = math.max(positions.endPos(cls.getModifiers()), start)
        for {
          nameStart <- Positions.findNameOffset(
            text,
            modifiersEnd,
            end,
            cls.getSimpleName().toString(),
          )
          headerStart = text.indexWhere(!_.isWhitespace, modifiersEnd)
        } yield JavaTopLevelType(
          cls,
          start,
          end,
          headerStart = math.min(headerStart, nameStart),
          nameEnd = nameStart + cls.getSimpleName().length(),
          previousEnd = previousEnd,
        )
      }
      .flatten
  }

  /**
   * A sealed type without a `permits` clause infers its subtypes from the
   * file, so they have to stay in it. Nested types are taken into account.
   */
  def hasSealedWithoutPermits(cu: CompilationUnitTree): Boolean = {
    var found = false
    new TreeScanner[Unit, Unit] {
      override def visitClass(node: ClassTree, p: Unit): Unit = {
        if (
          node.getModifiers().getFlags().contains(Modifier.SEALED) &&
          node.getPermitsClause().isEmpty()
        ) found = true
        super.visitClass(node, p)
      }
    }.scan(cu, ())
    found
  }

  def findEnclosingJavaClass(
      source: AbsolutePath,
      pos: l.Position,
  ): Option[JavaClass] =
    for {
      text <- text(source)
      tree <- get(source)
      result <- {
        val visitor = new EnclosingClassFinder(tree, text, pos)
        visitor.scan(tree, ())
        visitor.result
      }
    } yield result

  def findEnclosingIdentifier(
      source: AbsolutePath,
      pos: l.Position,
  ): Option[IdentifierTree] =
    for {
      text <- text(source)
      tree <- get(source)
      result <- {
        val visitor = new EnclosingIdentifierFinder(tree, text, pos)
        visitor.scan(tree, ())
        visitor.result
      }
    } yield result

  def findEnclosingJavaMethod(
      source: AbsolutePath,
      pos: l.Position,
  ): Option[JavaMethod] =
    for {
      text <- text(source)
      tree <- get(source)
      result <- {
        val visitor = new EnclosingMethodFinder(tree, text, pos)
        visitor.scan(tree, ())
        visitor.result
      }
    } yield result

  /**
   * Finds the variable declaration enclosing `pos`.
   *
   * @param onNameOnly when true, `pos` must be on the variable's name
   *   identifier; when false, anywhere within the declaration counts.
   */
  def findEnclosingJavaVariable(
      source: AbsolutePath,
      pos: l.Position,
      onNameOnly: Boolean = true,
  ): Option[JavaVariable] =
    for {
      text <- text(source)
      tree <- get(source)
      result <- {
        val visitor = new EnclosingVariableFinder(tree, text, pos, onNameOnly)
        visitor.scan(tree, ())
        visitor.result
      }
    } yield result

  /** Whether `pos` is inside a block, the only place for local variables. */
  def isInsideBlock(source: AbsolutePath, pos: l.Position): Boolean =
    (for {
      text <- text(source)
      tree <- get(source)
      block <- {
        val visitor = new EnclosingBlockFinder(tree, text, pos)
        visitor.scan(tree, ())
        visitor.result
      }
    } yield block).isDefined

  def findTypeCast(
      source: AbsolutePath,
      pos: l.Position,
  ): Option[JavaTypeCast] =
    for {
      text <- text(source)
      cu <- get(source)
      castTree <- {
        val visitor = new TypeCastFinder(cu, text, pos)
        visitor.scan(cu, ())
        visitor.result
      }
    } yield {
      val treePos = new TreePositions(cu)
      val lineMap =
        JavacPosition.makeLineMap(text.toCharArray(), text.length(), false)
      val castStart = treePos.startPos(castTree)
      val castEnd = treePos.endPos(castTree)
      val typeEnd = treePos.endPos(castTree.getType())
      val exprStart = treePos.startPos(castTree.getExpression())
      val exprEnd = treePos.endPos(castTree.getExpression())
      var closeParenPos = typeEnd
      while (closeParenPos < exprStart && text.charAt(closeParenPos) != ')')
        closeParenPos += 1
      val typeRangeEnd = closeParenPos + 1
      JavaTypeCast(
        range = JavaRange(
          Positions.toLspRange(lineMap, castStart, castEnd, text),
          castStart,
          castEnd,
        ),
        typeRange = JavaRange(
          Positions.toLspRange(lineMap, castStart, typeRangeEnd, text),
          castStart,
          typeRangeEnd,
        ),
        exprRange = JavaRange(
          Positions.toLspRange(lineMap, exprStart, exprEnd, text),
          exprStart,
          exprEnd,
        ),
      )
    }

  def memberAnnotations(
      source: AbsolutePath,
      member: JavaMember,
  ): List[JavaAnnotation] =
    (for {
      text <- text(source)
      cu <- get(source)
    } yield {
      val treePos = new TreePositions(cu)
      val lineMap =
        JavacPosition.makeLineMap(text.toCharArray(), text.length(), false)
      val rawAnnotations: Iterable[AnnotationTree] = member.tree match {
        case m: MethodTree => m.getModifiers().getAnnotations().asScala
        case v: VariableTree => v.getModifiers().getAnnotations().asScala
        case c: ClassTree => c.getModifiers().getAnnotations().asScala
        case _ => Iterable.empty
      }
      rawAnnotations.flatMap { ann =>
        val start = treePos.startPos(ann)
        val end = treePos.endPos(ann)
        if (start < 0 || end < 0) None
        else {
          val range = JavaRange(
            Positions.toLspRange(lineMap, start, end, text),
            startOffset = start,
            endOffset = end,
          )
          val nameStr = ann.getAnnotationType().toString()
          val argsRange =
            if (ann.getArguments().isEmpty()) None
            else {
              var openParen = start + 1
              while (openParen < end && text.charAt(openParen) != '(')
                openParen += 1
              var closeParen = end - 1
              while (closeParen > openParen && text.charAt(closeParen) != ')')
                closeParen -= 1
              if (openParen < closeParen) Some((openParen, closeParen))
              else None
            }
          Some(JavaAnnotation(nameStr, range, argsRange))
        }
      }.toList
    }).getOrElse(Nil)

  private def text(source: AbsolutePath): Option[String] =
    buffers.get(source).orElse(source.readTextOpt)

  def get(source: AbsolutePath): Option[CompilationUnitTree] =
    trees.get(source).orElse {
      text(source).flatMap(text => parse(source, text).map(_.tree))
    }

  def didChange(source: AbsolutePath): List[l.Diagnostic] = {
    text(source) match {
      case Some(text) =>
        parse(source, text) match {
          case Some(parsed) if parsed.diagnostics.isEmpty =>
            trees(source) = parsed.tree
            Nil
          case Some(parsed) =>
            val _ = trees.remove(source)
            parsed.diagnostics
          case None =>
            val _ = trees.remove(source)
            Nil
        }
      case None =>
        val _ = trees.remove(source)
        Nil
    }
  }

  private def parse(
      source: AbsolutePath,
      text: String,
  ): Option[ParsedJavaCompilationUnit] = {
    try {
      val input = Input.VirtualFile(source.toURI.toString, text)
      val context = new Context()
      val silentWriter =
        new java.io.PrintWriter(new java.io.StringWriter())
      Log.preRegister(context, silentWriter)
      context.put(Log.outKey, silentWriter)
      context.put(Log.errKey, silentWriter)
      val diagnostics = new DiagnosticCollector[JavaFileObject]()
      context.put(
        classOf[javax.tools.DiagnosticListener[?]],
        diagnostics,
      )
      val fileManager =
        new JavacFileManager(context, false, StandardCharsets.UTF_8)
      try {
        Options.instance(context).put("--enable-preview", "true")
        Options.instance(context).put("allowStringFolding", "false")
        fileManager.setLocation(
          javax.tools.StandardLocation.PLATFORM_CLASS_PATH,
          java.util.Collections.emptyList(),
        )
        fileManager.setContext(context)
        context.put(classOf[javax.tools.JavaFileManager], fileManager)
        val parserFactory = ParserFactory.instance(context)
        val javaSource =
          SourceJavaFileObject.make(text, URI.create(input.path))
        Log.instance(context).useSource(javaSource)
        val parser = parserFactory.newParser(
          text,
          false,
          true,
          true,
        )
        val cu = parser.parseCompilationUnit()
        cu.asInstanceOf[JavacJCTree.JCCompilationUnit].sourcefile = javaSource
        val lineMap = cu.getLineMap()
        Some(
          ParsedJavaCompilationUnit(
            tree = cu,
            diagnostics =
              diagnostics.getDiagnostics().asScala.toList.map { diagnostic =>
                JavaDiagnostics.toLspDiagnostic(lineMap, text, diagnostic)
              },
          )
        )
      } finally {
        fileManager.close()
      }
    } catch {
      case NonFatal(_) => None
    }
  }

  private abstract class EnclosingFinder[T](
      cu: CompilationUnitTree,
      text: String,
      targetPos: l.Position,
  ) extends TreePathScanner[Unit, Unit] {
    // Don't use `cu.getLineMap()` here: javac's `LineMapImpl.getLineNumber`
    // memoizes its last lookup in unsynchronized fields, and code-action
    // providers run concurrently over the same cached tree, so sharing its
    // line map across threads yields wrong line numbers (corrupt LSP ranges).
    // Each finder is used by a single thread, so a private line map built from
    // the same text is race-free and behaviorally identical.
    protected val lineMap: LineMap =
      JavacPosition.makeLineMap(text.toCharArray(), text.length(), false)
    protected val pos = new TreePositions(cu)
    protected val targetOffset: Int = lspPositionToOffset(lineMap, targetPos)
    protected var _result: Option[T] = None

    def result: Option[T] = _result

    protected def treeRange(tree: Tree): Option[JavaRange] = {
      val treeStart = pos.startPos(tree)
      val treeEnd = pos.endPos(tree)
      if (treeStart < 0 || treeEnd < 0) None
      else
        Some(
          JavaRange(
            Positions.toLspRange(lineMap, treeStart, treeEnd, text),
            startOffset = treeStart,
            endOffset = treeEnd,
          )
        )
    }

    protected def javaParameters(
        node: MethodTree,
        fallback: JavaRange,
    ): List[JavaParameter] =
      node
        .getParameters()
        .asScala
        .map { parameter =>
          JavaParameter(
            tree = parameter,
            name = parameter.getName().toString(),
            range = treeRange(parameter).getOrElse(fallback),
            typ = parameter.getType().toString(),
          )
        }
        .toList

    protected def javaVariable(
        node: VariableTree,
        ownerKind: Tree.Kind,
    ): Option[JavaVariable] = {
      val variableName = node.getName().toString()
      treeRange(node).map { range =>
        JavaVariable(
          tree = node,
          name = variableName,
          range = range,
          nameRange = findNameRange(
            lineMap,
            text,
            range.startOffset,
            range.endOffset,
            variableName,
          ).getOrElse(range),
          typ = Option(node.getType()) match {
            case Some(t) => t.toString()
            case None =>
              // This can happen if a variable is declared with inferred type.
              // This is going to change in Java 27, see https://bugs.openjdk.org/browse/JDK-8268850
              "var"
          },
          modifiers = node.getModifiers().getFlags().asScala.toSet,
          ownerKind = ownerKind,
        )
      }
    }
  }

  private class EnclosingMethodFinder(
      cu: CompilationUnitTree,
      text: String,
      targetPos: l.Position,
  ) extends EnclosingFinder[JavaMethod](cu, text, targetPos) {

    override def visitMethod(
        node: MethodTree,
        p: Unit,
    ): Unit = {
      val nodeStart = pos.startPos(node)
      val nodeEnd = pos.endPos(node)

      if (positionContains(targetOffset, nodeStart, nodeEnd)) {
        val methodName = node.getName().toString()
        val isConstructor = methodName == "<init>"
        val displayName =
          if (isConstructor)
            getCurrentPath().getParentPath().getLeaf() match {
              case parent: ClassTree => parent.getSimpleName().toString()
              case _ => methodName
            }
          else methodName

        val fullRange =
          JavaRange(
            Positions.toLspRange(lineMap, nodeStart, nodeEnd, text),
            startOffset = nodeStart,
            endOffset = nodeEnd,
          )
        methodNameRange(pos, lineMap, text, node, displayName).foreach {
          nameRange =>
            val body =
              bodyRange(lineMap, text, nameRange.endOffset, nodeEnd).getOrElse(
                fullRange
              )
            _result = Some(
              JavaMethod(
                tree = node,
                name = displayName,
                range = fullRange,
                nameRange = nameRange,
                bodyRange = body,
                returnType =
                  if (isConstructor) "" else methodReturnType(node),
                parameters = javaParameters(node, fullRange),
                isConstructor = isConstructor,
              )
            )
        }
        super.visitMethod(node, p)
      }

    }
  }

  private class EnclosingVariableFinder(
      cu: CompilationUnitTree,
      text: String,
      targetPos: l.Position,
      onNameOnly: Boolean,
  ) extends EnclosingFinder[JavaVariable](cu, text, targetPos) {

    override def visitVariable(
        node: VariableTree,
        p: Unit,
    ): Unit = {
      val nodeStart = pos.startPos(node)
      val nodeEnd = pos.endPos(node)
      if (positionContains(targetOffset, nodeStart, nodeEnd)) {
        val name = node.getName().toString()
        val actualNodeStart =
          Positions
            .findNameOffset(text, nodeStart, nodeEnd, name)
            .getOrElse(nodeStart)
        val actualNodeEnd = actualNodeStart + name.length()
        if (
          !onNameOnly ||
          positionContains(targetOffset, actualNodeStart, actualNodeEnd)
        ) {
          val parentPath = getCurrentPath().getParentPath()
          val ownerKind =
            if (parentPath == null) Tree.Kind.COMPILATION_UNIT
            else parentPath.getLeaf().getKind()
          _result = javaVariable(node, ownerKind)
        }
      }
      super.visitVariable(node, p)
    }
  }

  private class EnclosingIdentifierFinder(
      cu: CompilationUnitTree,
      text: String,
      targetPos: l.Position,
  ) extends EnclosingFinder[IdentifierTree](cu, text, targetPos) {

    override def visitIdentifier(
        node: IdentifierTree,
        p: Unit,
    ): Unit = {
      val nodeStart = pos.startPos(node)
      val nodeEnd = pos.endPos(node)
      if (positionContains(targetOffset, nodeStart, nodeEnd)) {
        _result = Some(node)
      }
      super.visitIdentifier(node, p)
    }
  }

  private class EnclosingClassFinder(
      cu: CompilationUnitTree,
      text: String,
      targetPos: l.Position,
  ) extends EnclosingFinder[JavaClass](cu, text, targetPos) {

    override def visitClass(
        node: ClassTree,
        p: Unit,
    ): Unit = {
      val nodeStart = pos.startPos(node)
      val nodeEnd = pos.endPos(node)
      if (positionContains(targetOffset, nodeStart, nodeEnd)) {
        if (node.getKind() == Tree.Kind.CLASS) {
          val name = node.getSimpleName().toString()
          if (name.nonEmpty) {
            for {
              nameRange <- findNameRange(
                lineMap,
                text,
                nodeStart,
                nodeEnd,
                name,
              )
              body <- bodyRange(lineMap, text, nameRange.endOffset, nodeEnd)
            } {
              val members =
                node
                  .getMembers()
                  .asScala
                  .collect[Option[JavaMember]] {
                    case method: MethodTree =>
                      val methodName = method.getName().toString()
                      val isConstructor = methodName == "<init>"
                      val displayName = if (isConstructor) name else methodName
                      treeRange(method).map { range =>
                        val nameRange =
                          methodNameRange(
                            pos,
                            lineMap,
                            text,
                            method,
                            displayName,
                          ).getOrElse(range)
                        val body =
                          bodyRange(
                            lineMap,
                            text,
                            nameRange.endOffset,
                            range.endOffset,
                          )
                            .getOrElse(range)
                        JavaMethod(
                          tree = method,
                          name = displayName,
                          range = range,
                          nameRange = nameRange,
                          bodyRange = body,
                          returnType =
                            if (isConstructor) "" else methodReturnType(method),
                          parameters = javaParameters(method, range),
                          isConstructor = isConstructor,
                        )
                      }
                    case field: VariableTree =>
                      javaVariable(field, Tree.Kind.CLASS)
                  }
                  .flatten
                  .toList
              _result = Some(
                JavaClass(
                  tree = node,
                  name = name,
                  range = treeRange(node).getOrElse(nameRange),
                  nameRange = nameRange,
                  bodyRange = body,
                  modifiers = node.getModifiers().getFlags().asScala.toSet,
                  members = members,
                  typeParameters = node
                    .getTypeParameters()
                    .asScala
                    .map(_.getName().toString())
                    .toList,
                )
              )
            }
          }
        }
        super.visitClass(node, p)
      }
    }
  }

  private class EnclosingBlockFinder(
      cu: CompilationUnitTree,
      text: String,
      targetPos: l.Position,
  ) extends EnclosingFinder[BlockTree](cu, text, targetPos) {
    override def visitBlock(node: BlockTree, p: Unit): Unit = {
      if (positionContains(targetOffset, pos.startPos(node), pos.endPos(node)))
        _result = Some(node)
      super.visitBlock(node, p)
    }
  }

  private class TypeCastFinder(
      cu: CompilationUnitTree,
      text: String,
      targetPos: l.Position,
  ) extends EnclosingFinder[TypeCastTree](cu, text, targetPos) {
    override def visitTypeCast(node: TypeCastTree, p: Unit): Unit = {
      val nodeStart = pos.startPos(node)
      val nodeEnd = pos.endPos(node)
      if (positionContains(targetOffset, nodeStart, nodeEnd))
        _result = Some(node)
      super.visitTypeCast(node, p)
    }
  }

  private class TreePositions(cu: CompilationUnitTree) {
    private val endPosTable =
      cu.asInstanceOf[JavacJCTree.JCCompilationUnit].endPositions
    def startPos(tree: Tree): Int =
      tree.asInstanceOf[JavacJCTree].getStartPosition()
    def endPos(tree: Tree): Int =
      tree.asInstanceOf[JavacJCTree].getEndPosition(endPosTable)
  }

  private def positionContains(
      targetOffset: Int,
      startPos: Int,
      endPos: Int,
  ): Boolean =
    startPos >= 0 && endPos >= 0 &&
      startPos <= targetOffset && targetOffset <= endPos

  private def lspPositionToOffset(
      lineMap: LineMap,
      pos: l.Position,
  ): Int =
    lineMap.getPosition(pos.getLine() + 1L, pos.getCharacter() + 1L).toInt

  private def methodReturnType(node: MethodTree): String =
    Option(node.getReturnType()).map(_.toString()).getOrElse("void")

  /** The range of a method's name identifier within its declaration. */
  private def methodNameRange(
      pos: TreePositions,
      lineMap: LineMap,
      text: String,
      node: MethodTree,
      name: String,
  ): Option[JavaRange] = {
    val nodeStart = pos.startPos(node)
    val nodeEnd = pos.endPos(node)
    val returnType = node.getReturnType()
    val nameStartPos =
      if (returnType != null) pos.endPos(returnType) else nodeStart
    val params = node.getParameters()
    val nameEndPos =
      if (!params.isEmpty()) pos.startPos(params.get(0))
      else if (node.getBody() != null) pos.startPos(node.getBody())
      else nodeEnd
    findNameRange(lineMap, text, nameStartPos, nameEndPos, name)
  }

  private def bodyRange(
      lineMap: LineMap,
      text: String,
      startPos: Int,
      endPos: Int,
  ): Option[JavaRange] = {
    if (startPos < 0 || endPos < 0) None
    else {
      var offset = startPos
      val searchEnd = Math.min(endPos, text.length())
      var openBrace: Option[Int] = None
      while (offset < searchEnd && openBrace.isEmpty) {
        if (text.charAt(offset) == '{') openBrace = Some(offset)
        offset += 1
      }
      openBrace.map { brace =>
        JavaRange(
          Positions.toLspRange(lineMap, brace + 1, endPos - 1, text),
          startOffset = brace + 1,
          endOffset = endPos - 1,
        )
      }
    }
  }

  private def findNameRange(
      lineMap: LineMap,
      text: String,
      startPos: Int,
      endPos: Int,
      name: String,
  ): Option[JavaRange] = {
    Positions.findNameOffset(text, startPos, endPos, name).map { offset =>
      val endOffset = offset + name.length()
      JavaRange(
        Positions.toLspRange(lineMap, offset, endOffset, text),
        startOffset = offset,
        endOffset = endOffset,
      )
    }
  }

  private case class ParsedJavaCompilationUnit(
      tree: CompilationUnitTree,
      diagnostics: List[l.Diagnostic],
  )

}

object JavaTrees {

  /**
   * Returns the insertion point right after the leading fields of `cls`.
   *
   * This is the default location for inserting generated members (default
   * constructor, getters, setters, ...).
   */
  def insertPointAfterFields(
      cls: JavaClass,
      text: String,
  ): InsertPoint = {
    val start = cls.members
      .takeWhile {
        case _: JavaVariable => true
        case _ => false
      }
      .lastOption
      .map(m => PositionWithOffset(m.range.getEnd(), m.range.endOffset))
      .getOrElse(
        PositionWithOffset(cls.bodyRange.getStart(), cls.bodyRange.startOffset)
      )

    val nextMember = cls.members
      .filter(_.range.startOffset > start.offset)
      .minByOption(_.range.startOffset)
    val expandedEnd = nextMember
      .map(member =>
        PositionWithOffset(member.range.getStart(), member.range.startOffset)
      )
      .getOrElse(start)

    val canExpand =
      nextMember.nonEmpty &&
        expandedEnd.offset > start.offset &&
        expandedEnd.offset <= text.length &&
        text
          .substring(start.offset, expandedEnd.offset)
          .forall(_.isWhitespace) &&
        isValidLspRange(start.position, expandedEnd.position)

    val end = if (canExpand) expandedEnd else start
    InsertPoint(
      new l.Range(start.position, end.position),
      start.offset,
      end.offset,
      isInsertion = !canExpand,
    )
  }

  def insertPointAtBodyEnd(
      bodyRange: JavaRange,
      text: String,
  ): InsertPoint = {
    val end = PositionWithOffset(bodyRange.getEnd(), bodyRange.endOffset)
    val bodyText = text.substring(bodyRange.startOffset, bodyRange.endOffset)

    if (bodyText.forall(_.isWhitespace)) {
      InsertPoint(
        bodyRange.range,
        bodyRange.startOffset,
        bodyRange.endOffset,
        isInsertion = false,
      )
    } else {
      val closeLinePrefix = linePrefix(text, bodyRange.endOffset)
      val start =
        if (closeLinePrefix.forall(_.isWhitespace))
          PositionWithOffset(
            new l.Position(end.position.getLine(), 0),
            end.offset - closeLinePrefix.length,
          )
        else {
          val trailingWhitespace =
            closeLinePrefix.reverse.takeWhile(_.isWhitespace)
          PositionWithOffset(
            new l.Position(
              end.position.getLine(),
              end.position.getCharacter() - trailingWhitespace.length,
            ),
            end.offset - trailingWhitespace.length,
          )
        }

      InsertPoint(
        new l.Range(start.position, end.position),
        start.offset,
        end.offset,
        isInsertion = start.offset == end.offset,
      )
    }
  }

  def isValid(tree: Tree): Boolean = {
    def isErrorName(name: Name): Boolean =
      name != null && name.contentEquals(
        "<error>"
      )
    tree match {
      case jcTree: JCTree if !jcTree.hasTag(Tag.ERRONEOUS) =>
        jcTree match {
          case varDecl: JCVariableDecl => !isErrorName(varDecl.name)
          case methodDecl: JCMethodDecl => !isErrorName(methodDecl.name)
          case classDecl: JCClassDecl => !isErrorName(classDecl.name)
          case _ => true
        }
      case _ => false
    }
  }

  private def isValidLspRange(start: l.Position, end: l.Position): Boolean =
    end.getLine() > start.getLine() ||
      (end.getLine() == start.getLine() && end.getCharacter() >= start
        .getCharacter())

  private def linePrefix(text: String, offset: Int): String =
    text.substring(text.lastIndexOf('\n', offset - 1) + 1, offset)

  private case class PositionWithOffset(position: l.Position, offset: Int)
}

case class JavaTopLevelType(
    tree: ClassTree,
    startOffset: Int,
    endOffset: Int,
    headerStart: Int,
    nameEnd: Int,
    previousEnd: Int,
) {
  def name: String = tree.getSimpleName().toString()
}

case class InsertPoint(
    range: l.Range,
    startOffset: Int,
    endOffset: Int,
    isInsertion: Boolean,
)

case class JavaRange(
    range: l.Range,
    startOffset: Int,
    endOffset: Int,
) {
  export range.{getEnd, getStart}
}

sealed trait JavaMember {
  def tree: Tree
  def name: String
  def range: JavaRange
}

trait HasModifiers {
  def modifiers: Set[Modifier]
  def isStatic: Boolean = modifiers.contains(Modifier.STATIC)
  def isFinal: Boolean = modifiers.contains(Modifier.FINAL)
  def isAbstract: Boolean = modifiers.contains(Modifier.ABSTRACT)
  def isPublic: Boolean = modifiers.contains(Modifier.PUBLIC)
  def isProtected: Boolean = modifiers.contains(Modifier.PROTECTED)
  def isPrivate: Boolean = modifiers.contains(Modifier.PRIVATE)
}

case class JavaParameter(
    tree: VariableTree,
    name: String,
    range: JavaRange,
    typ: String,
) extends JavaMember

case class JavaClass(
    tree: ClassTree,
    name: String,
    range: JavaRange,
    nameRange: JavaRange,
    bodyRange: JavaRange,
    modifiers: Set[Modifier],
    members: List[JavaMember],
    typeParameters: List[String],
) extends JavaMember
    with HasModifiers

case class JavaMethod(
    tree: MethodTree,
    name: String,
    range: JavaRange,
    nameRange: JavaRange,
    bodyRange: JavaRange,
    returnType: String,
    parameters: List[JavaParameter] = Nil,
    isConstructor: Boolean = false,
) extends JavaMember

case class JavaVariable(
    tree: VariableTree,
    name: String,
    range: JavaRange,
    nameRange: JavaRange,
    typ: String,
    modifiers: Set[Modifier],
    ownerKind: Tree.Kind,
) extends JavaMember
    with HasModifiers {
  def hasInitializer: Boolean = tree.getInitializer() != null
  def isStandaloneDeclaration: Boolean =
    ownerKind != Tree.Kind.METHOD && ownerKind != Tree.Kind.TRY
}

case class JavaTypeCast(
    range: JavaRange,
    typeRange: JavaRange,
    exprRange: JavaRange,
)

case class JavaAnnotation(
    name: String,
    range: JavaRange,
    argsRange: Option[(Int, Int)],
)
