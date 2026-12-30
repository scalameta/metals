package scala.meta.internal.headercompilers;

import com.sun.source.tree.PrimitiveTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.Plugin;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.source.util.Trees;
import com.sun.tools.javac.api.BasicJavacTask;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.Symbol.ClassSymbol;
import com.sun.tools.javac.code.TypeTag;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeInfo;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.tree.TreeTranslator;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.Name;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.lang.model.type.TypeKind;

/**
 * This is a Java compiler plugin that can be enabled with -Xplugin:MetalsHeaderCompiler to do
 * "header compilation" (aka. outline compilation) where bodies of methods and fields are removed.
 * This is useful for two reasons:
 *
 * <ul>
 *   <li>Performance - No need to typecheck large bodies of code
 *   <li>Functionality - We don't need noisy diagnostics from files that the user is not looking at
 *       in the IDE
 * </ul>
 */
public class MetalsJavaHeaderCompilerPlugin implements Plugin {

  @Override
  public String getName() {
    return "MetalsHeaderCompiler";
  }

  @Override
  public void init(JavacTask task, String... args) {
    Trees trees = Trees.instance(task);
    var options = new Options();
    for (var arg : args) {
      if (arg.startsWith("-keep-bodies:")) {
        options.ignoreFiles.add(arg.substring("-keep-bodies:".length()));
      }
      if (arg.startsWith("-verbose")) {
        options.verbose = true;
      }
    }
    task.addTaskListener(new JavaTaskListener(trees, task, options));
  }

  private static class Options {
    private Set<String> ignoreFiles = new HashSet<>();
    private boolean verbose = false;

    public boolean isIgnored(String fileName) {
      if (ignoreFiles.contains(fileName)) {
        return true;
      }
      // Allow ignoring files by their suffix because it's tricky to get
      // it 100% correct with URIs inside jar files. This lets you do
      // `-keep-bodies:Foo.java` and it mostly works as you expect it to.
      for (var ignoreFile : ignoreFiles) {
        if (fileName.endsWith(ignoreFile)) {
          return true;
        }
      }
      return false;
    }
  }

  private static class JavaTaskListener implements TaskListener {
    private final Trees trees;
    private final JavacTask task;
    private final Options options;

    public JavaTaskListener(Trees trees, JavacTask task, Options options) {
      this.trees = trees;
      this.task = task;
      this.options = options;
    }

    @Override
    public void started(TaskEvent event) {
      if (event.getKind() != TaskEvent.Kind.ENTER) {
        return;
      }
      var fileName = event.getCompilationUnit().getSourceFile().getName();
      if (options.isIgnored(fileName)) {
        if (options.verbose) {
          System.out.println(
              String.format(
                  "Header compiler: ignoring file %s because it matches an ignore pattern from"
                      + " -keep-bodies",
                  fileName));
        }
        return;
      }

      // Get the compilation unit and transform it
      var compilationUnit = event.getCompilationUnit();
      // We can't easily get the context without casting to BasicJavacTask
      // For now, let's try accessing TreeMaker without it
      var context = ((BasicJavacTask) task).getContext();
      var translator = new BodyRemoverTranslator(context, trees);
      translator.translate((JCTree) compilationUnit);
    }
  }

  private static class BodyRemoverTranslator extends TreeTranslator {

    private final TreeMaker treeMaker;
    private final Trees trees;
    private int annotationTypeLevel = 0;
    private int classLevel = 0;
    private int executableLevel = 0;
    private boolean interfaceContext = false;
    private final Map<Name, EnumInfo> enumInfoByName = new HashMap<>();

    public BodyRemoverTranslator(Context context, Trees trees) {
      this.treeMaker = TreeMaker.instance(context);
      this.trees = trees;
    }

    @Override
    public void visitClassDef(JCClassDecl classDecl) {
      int previousExecutableLevel = executableLevel;
      executableLevel = 0;
      boolean isAnnotation = (classDecl.mods.flags & Flags.ANNOTATION) != 0;
      boolean previousInterfaceContext = interfaceContext;
      interfaceContext = (classDecl.mods.flags & Flags.INTERFACE) != 0;
      Map<Name, EnumInfo> newlyRegisteredEnums = registerLocalEnums(classDecl);
      enumInfoByName.putAll(newlyRegisteredEnums);
      classLevel++;
      if (isAnnotation) {
        annotationTypeLevel++;
      }
      // Blank final fields get a default value, so initializers can't assign them again.
      for (JCTree def : classDecl.defs) {
        if (def instanceof JCBlock initializer) {
          initializer.stats = List.nil();
        }
      }
      try {
        super.visitClassDef(classDecl);
      } finally {
        executableLevel = previousExecutableLevel;
        if (isAnnotation) {
          annotationTypeLevel--;
        }
        classLevel--;
        interfaceContext = previousInterfaceContext;
        for (Map.Entry<Name, EnumInfo> entry : newlyRegisteredEnums.entrySet()) {
          Name enumName = entry.getKey();
          EnumInfo registeredInfo = entry.getValue();
          EnumInfo currentInfo = enumInfoByName.get(enumName);
          if (currentInfo == registeredInfo) {
            enumInfoByName.remove(enumName);
          }
        }
      }
    }

    @Override
    public void visitBlock(JCBlock block) {
      executableLevel++;
      try {
        super.visitBlock(block);
      } finally {
        executableLevel--;
      }
    }

    /**
     * Returns the explicit this(...) or super(...) invocation preceded by the local declarations
     * its arguments may refer to, or an empty list if there is none. Other statements are dropped,
     * so blank locals get a default value. They also stop being final, because a retained
     * expression may still assign them. An if statement with a throwing branch is kept without its
     * bodies, as its condition may declare pattern variables for the rest of the constructor.
     */
    private List<JCStatement> constructorPrologue(List<JCStatement> statements) {
      List<JCStatement> reversed = List.nil();
      for (JCStatement statement : statements) {
        if (isConstructorCall(statement)) {
          return reversed.prepend(statement).reverse();
        }
        if (statement instanceof JCVariableDecl local) {
          if (local.init == null) {
            local.init = getDefaultValue(local.vartype, getTypeKindFromTree(local.vartype));
            local.mods.flags &= ~Flags.FINAL;
          }
          reversed = reversed.prepend(local);
        } else if (statement instanceof JCClassDecl) {
          reversed = reversed.prepend(statement);
        } else if (statement instanceof JCIf conditional
            && (endsWithThrow(conditional.thenpart) || endsWithThrow(conditional.elsepart))) {
          conditional.thenpart = pruneBranch(conditional.thenpart);
          conditional.elsepart = pruneBranch(conditional.elsepart);
          reversed = reversed.prepend(conditional);
        }
      }
      return List.nil();
    }

    private boolean endsWithThrow(JCStatement branch) {
      return branch instanceof JCThrow
          || (branch instanceof JCBlock block && block.stats.last() instanceof JCThrow);
    }

    private JCStatement pruneBranch(JCStatement branch) {
      if (branch == null) {
        return null;
      }
      return endsWithThrow(branch)
          ? treeMaker.Throw(treeMaker.Literal(TypeTag.BOT, null))
          : treeMaker.Block(0, List.nil());
    }

    // Not using TreeInfo.isSelfCall, which newer JDKs removed, or its replacement
    // TreeInfo.isConstructorCall, which older JDKs don't have. The plugin runs
    // inside the javac of whichever JDK the user has.
    private boolean isConstructorCall(JCStatement statement) {
      if (!(statement instanceof JCExpressionStatement)) {
        return false;
      }
      JCExpression expression = ((JCExpressionStatement) statement).expr;
      if (!(expression instanceof JCMethodInvocation)) {
        return false;
      }
      Name name = TreeInfo.name(((JCMethodInvocation) expression).meth);
      return name != null && (name.contentEquals("this") || name.contentEquals("super"));
    }

    @Override
    public void visitMethodDef(JCMethodDecl methodDecl) {

      boolean isConstructor = methodDecl.getName().toString().equals("<init>");
      if (isConstructor) {
        // Dropping an explicit this(...) or super(...) invents an implicit
        // super(), which can make a valid dependency fail attribution and stop
        // flow analysis before javac reports errors in kept callers. Keep that
        // invocation, including its arguments and original positions, and any
        // local declarations before it (allowed since Java 25), because the
        // arguments may refer to them.
        if (methodDecl.body == null) {
          methodDecl.body = treeMaker.Block(0, List.nil());
        } else {
          methodDecl.body.stats = constructorPrologue(methodDecl.body.stats);
        }
        executableLevel++;
        try {
          super.visitMethodDef(methodDecl);
        } finally {
          executableLevel--;
        }
        return;
      }

      if (annotationTypeLevel > 0 && methodDecl.defaultValue != null) {
        TypeKind returnTypeKind = getTypeKindFromTree(methodDecl.getReturnType());
        JCExpression defaultValue =
            getAnnotationDefaultValue(methodDecl.getReturnType(), returnTypeKind);
        if (defaultValue != null) {
          methodDecl.defaultValue = defaultValue;
        } else {
          methodDecl.defaultValue = null;
        }
      }

      if (methodDecl.body == null) {
        executableLevel++;
        try {
          super.visitMethodDef(methodDecl);
        } finally {
          executableLevel--;
        }
        return;
      }

      Tree returnTypeTree = methodDecl.getReturnType();
      if (returnTypeTree == null) {
        super.visitMethodDef(methodDecl);
        return; // Should not happen for valid code
      }

      TypeKind returnTypeKind = getTypeKindFromTree(returnTypeTree);

      // Generate the default return value expression based on the type
      JCExpression defaultValue = getDefaultValue(methodDecl, returnTypeKind);

      List<JCStatement> newStatements;

      if (returnTypeKind == TypeKind.VOID) {
        // For void methods, create an empty list of statements.
        newStatements = List.nil();
      } else {
        // For other methods, create a 'return <defaultValue>;' statement.
        newStatements = List.of(treeMaker.Return(defaultValue));
      }

      // Create a new method body block with the new statements.
      methodDecl.body = treeMaker.Block(0, newStatements);

      executableLevel++;
      try {
        super.visitMethodDef(methodDecl);
      } finally {
        executableLevel--;
      }
    }

    @Override
    public void visitVarDef(JCVariableDecl varDecl) {

      boolean isParameter = (varDecl.mods.flags & Flags.PARAMETER) != 0;
      boolean isEnumConstant = (varDecl.mods.flags & Flags.ENUM) != 0;
      boolean isFieldContext = classLevel > 0 && executableLevel == 0;
      if (isFieldContext && !isParameter && !isEnumConstant) {
        // Constant values remain part of the header: retained constructor
        // arguments and kept callers can use them as switch labels. This runs
        // before attribution: this is only a syntactic filter, and javac owns
        // name resolution and type checking, including errors in invalid source.
        // Keep pruning nonconstant initializers.
        boolean isFinal = (varDecl.mods.flags & Flags.FINAL) != 0 || interfaceContext;
        boolean constantCandidate =
            isFinal
                && isConstantTypeSyntax(varDecl.getType())
                && hasConstantExpressionSyntax(varDecl.init);
        if (!constantCandidate) {
          if (isFinal
              && TreeInfo.typeIn(varDecl.vartype) instanceof JCPrimitiveTypeTree primitive) {
            varDecl.init = getNonconstantPrimitiveDefault(primitive, varDecl);
          } else {
            TypeKind fieldTypeKind = getTypeKindFromTree(varDecl.getType());
            varDecl.init = getDefaultValue(varDecl.getType(), fieldTypeKind);
          }
        }
      }
      super.visitVarDef(varDecl);
    }

    private JCExpression getNonconstantPrimitiveDefault(
        JCPrimitiveTypeTree primitive, JCVariableDecl field) {
      // A literal would turn a final runtime value into a constant variable,
      // changing reachability in retained code. (new T[1])[0] has the same
      // default value and primitive type without being a constant expression
      // or referencing helper methods or wrapper classes.
      int previousPosition = treeMaker.pos;
      treeMaker.at(field.init == null ? field.pos : field.init.pos);
      try {
        return treeMaker.Indexed(
            treeMaker.NewArray(
                treeMaker.TypeIdent(primitive.typetag), List.of(treeMaker.Literal(1)), null),
            treeMaker.Literal(0));
      } finally {
        treeMaker.at(previousPosition);
      }
    }

    private boolean isConstantTypeSyntax(Tree tree) {
      if (tree instanceof JCAnnotatedType annotated) {
        return isConstantTypeSyntax(annotated.underlyingType);
      }
      return tree instanceof PrimitiveTypeTree || (tree != null && isStringType(tree));
    }

    private boolean hasConstantExpressionSyntax(JCExpression expression) {
      if (expression == null) {
        return false;
      }
      switch (expression.getKind()) {
        case BOOLEAN_LITERAL:
        case CHAR_LITERAL:
        case INT_LITERAL:
        case LONG_LITERAL:
        case FLOAT_LITERAL:
        case DOUBLE_LITERAL:
        case STRING_LITERAL:
        case IDENTIFIER:
          return true;
        case MEMBER_SELECT:
          return hasConstantExpressionSyntax(((JCFieldAccess) expression).selected);
        case PARENTHESIZED:
          return hasConstantExpressionSyntax(((JCParens) expression).expr);
        case TYPE_CAST:
          JCTypeCast cast = (JCTypeCast) expression;
          return isConstantTypeSyntax(cast.clazz) && hasConstantExpressionSyntax(cast.expr);
        case UNARY_PLUS:
        case UNARY_MINUS:
        case BITWISE_COMPLEMENT:
        case LOGICAL_COMPLEMENT:
          return hasConstantExpressionSyntax(((JCUnary) expression).arg);
        case CONDITIONAL_EXPRESSION:
          JCConditional conditional = (JCConditional) expression;
          return hasConstantExpressionSyntax(conditional.cond)
              && hasConstantExpressionSyntax(conditional.truepart)
              && hasConstantExpressionSyntax(conditional.falsepart);
        case MULTIPLY:
        case DIVIDE:
        case REMAINDER:
        case PLUS:
        case MINUS:
        case LEFT_SHIFT:
        case RIGHT_SHIFT:
        case UNSIGNED_RIGHT_SHIFT:
        case LESS_THAN:
        case GREATER_THAN:
        case LESS_THAN_EQUAL:
        case GREATER_THAN_EQUAL:
        case EQUAL_TO:
        case NOT_EQUAL_TO:
        case AND:
        case XOR:
        case OR:
        case CONDITIONAL_AND:
        case CONDITIONAL_OR:
          JCBinary binary = (JCBinary) expression;
          return hasConstantExpressionSyntax(binary.lhs) && hasConstantExpressionSyntax(binary.rhs);
        default:
          return false;
      }
    }

    private TypeKind getTypeKindFromTree(Tree typeTree) {
      // Check if the tree is a primitive type tree (int, boolean, etc.)
      if (typeTree instanceof PrimitiveTypeTree) {
        return ((PrimitiveTypeTree) typeTree).getPrimitiveTypeKind();
      }
      // Handle null typeTree case
      if (typeTree == null) {
        return TypeKind.DECLARED; // Default to object type for null trees
      }
      // The `void` keyword is its own special kind of tree node.
      // Tree.Kind is about syntax, TypeKind is about the type system.
      if (typeTree.getKind() == Tree.Kind.IDENTIFIER && "void".equals(typeTree.toString())) {
        return TypeKind.VOID;
      }
      // Any other kind of tree (Identifier, ParameterizedType, etc.) represents
      // a non-primitive type (an object, an array) which defaults to null.
      // We use DECLARED as a general-purpose stand-in for all of these.
      return TypeKind.DECLARED;
    }

    private JCExpression getDefaultValue(Tree tree, TypeKind kind) {
      switch (kind) {
        case BOOLEAN:
          return treeMaker.Literal(TypeTag.BOOLEAN, 0); // 0 represents false
        case BYTE:
          return treeMaker.Literal(TypeTag.BYTE, 0);
        case SHORT:
          return treeMaker.Literal(TypeTag.SHORT, 0);
        case INT:
          return treeMaker.Literal(TypeTag.INT, 0);
        case LONG:
          return treeMaker.Literal(TypeTag.LONG, 0L);
        case CHAR:
          return treeMaker.Literal(TypeTag.CHAR, 0);
        case FLOAT:
          return treeMaker.Literal(TypeTag.FLOAT, 0.0f);
        case DOUBLE:
          return treeMaker.Literal(TypeTag.DOUBLE, 0.0d);
        case VOID:
          return null; // Should be handled by the caller.
        // All non-primitive types (objects, arrays) default to null.
        case DECLARED:
        case ARRAY:
        case TYPEVAR:
          return treeMaker.Literal(TypeTag.BOT, null);
        case ERROR:
        default:
          throw new IllegalArgumentException(
              "Unsupported type kind: " + kind + " for tree: " + tree);
      }
    }

    private JCExpression getAnnotationDefaultValue(Tree tree, TypeKind kind) {
      switch (kind) {
        case BOOLEAN:
          return treeMaker.Literal(TypeTag.BOOLEAN, 0);
        case BYTE:
          return treeMaker.Literal(TypeTag.BYTE, (byte) 0);
        case SHORT:
          return treeMaker.Literal(TypeTag.SHORT, (short) 0);
        case INT:
          return treeMaker.Literal(TypeTag.INT, 0);
        case LONG:
          return treeMaker.Literal(TypeTag.LONG, 0L);
        case CHAR:
          return treeMaker.Literal(TypeTag.CHAR, (char) 0);
        case FLOAT:
          return treeMaker.Literal(TypeTag.FLOAT, 0.0f);
        case DOUBLE:
          return treeMaker.Literal(TypeTag.DOUBLE, 0.0d);
        case DECLARED:
          if (tree == null) {
            return null;
          }
          if (isStringType(tree)) {
            return treeMaker.Literal("");
          }
          JCExpression enumDefault = getEnumDefaultValue(tree);
          if (enumDefault != null) {
            return enumDefault;
          }
          return null;
        case ARRAY:
        case TYPEVAR:
        case VOID:
        case ERROR:
        default:
          return null;
      }
    }

    private boolean isStringType(Tree tree) {
      String typeText = tree.toString();
      return "String".equals(typeText) || "java.lang.String".equals(typeText);
    }

    private JCExpression getEnumDefaultValue(Tree tree) {
      Name enumName = extractSimpleName(tree);
      if (enumName == null) {
        return null;
      }
      EnumInfo info = enumInfoByName.get(enumName);
      if (info == null || info.firstConstant == null) {
        return null;
      }
      JCExpression enumType = info.createTypeExpression(treeMaker);
      if (enumType == null) {
        if (tree instanceof JCExpression expression) {
          enumType = expression;
        } else {
          enumType = treeMaker.Ident(enumName);
        }
      }
      return treeMaker.Select(enumType, info.firstConstant);
    }

    private Name extractSimpleName(Tree tree) {
      if (tree instanceof JCIdent) {
        return ((JCIdent) tree).name;
      }
      if (tree instanceof JCFieldAccess) {
        return ((JCFieldAccess) tree).name;
      }
      return null;
    }

    private Map<Name, EnumInfo> registerLocalEnums(JCClassDecl classDecl) {
      Map<Name, EnumInfo> result = new HashMap<>();
      for (JCTree def : classDecl.defs) {
        if (def instanceof JCClassDecl nested && (nested.mods.flags & Flags.ENUM) != 0) {
          Name enumName = nested.name;
          Name firstConstant = findFirstEnumConstant(nested);
          if (firstConstant != null) {
            ClassSymbol symbol =
                nested.sym instanceof ClassSymbol ? (ClassSymbol) nested.sym : null;
            result.put(enumName, new EnumInfo(symbol, enumName, firstConstant));
          }
        }
      }
      return result;
    }

    private Name findFirstEnumConstant(JCClassDecl enumDecl) {
      for (JCTree def : enumDecl.defs) {
        if (def instanceof JCVariableDecl varDecl && (varDecl.mods.flags & Flags.ENUM) != 0) {
          return varDecl.name;
        }
      }
      return null;
    }

    private static final class EnumInfo {
      private final ClassSymbol symbol;
      private final Name simpleName;
      private final Name firstConstant;

      private EnumInfo(ClassSymbol symbol, Name simpleName, Name firstConstant) {
        this.symbol = symbol;
        this.simpleName = simpleName;
        this.firstConstant = firstConstant;
      }

      private JCExpression createTypeExpression(TreeMaker treeMaker) {
        if (symbol != null) {
          return treeMaker.QualIdent(symbol);
        }
        return treeMaker.Ident(simpleName);
      }
    }
  }
}
