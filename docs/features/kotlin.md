---
id: kotlin
title: Kotlin support
---

Metals 2.0 supports Kotlin source files (`.kt`), alone or next to Scala and
Java sources in the same workspace. Kotlin support is experimental: its features
and limits can change in each release.

## Features

- **Indexing.** Metals indexes the `.kt` files of build targets at startup,
  when you save a file and when a closed file changes on disk. It also reads the
  `.kt` files in the source jars of dependencies.
- **Workspace symbol search** finds Kotlin declarations.
- **Go to definition from a `.kt` file** goes to Kotlin and Java sources of the
  workspace, and to the sources of library dependencies.
- **Go to definition from Java and Scala** goes to the Kotlin sources of
  library dependencies. Java calls a top-level Kotlin function through a JVM
  facade class, for example `CollectionsKt.listOf`, and go to definition works
  there too.
- **Hover, completion and go to type definition** in `.kt` files come from the
  Kotlin presentation compiler.
- **Diagnostics** in `.kt` files come from the Kotlin presentation compiler
  while you type, when the `presentation-compiler-diagnostics` option is on
  (the default).
- **Compile on save.** When you save a changed `.kt` file, Metals compiles its
  build target. This needs the `build-on-change` option (on by default), a BSP
  build server and a build target that the server can compile. Metals skips the
  targets of MBT and of the MBT importers.
- **New files.** When you open a new empty `.kt` file in a source directory that
  the build reports, Metals adds a `package` line, for example `package a.b` for
  `a/b/Main.kt`. MBT `sources` globs report files, so a file that only a glob
  covers stays without a package line.

The Kotlin presentation compiler reads the Java and Kotlin sources of its build
target and of the targets that it depends on. For open files, it reads the text
in the editor, also before you save. After a target that it depends on compiles
successfully, a running Kotlin presentation compiler restarts, and its next
analysis reads the new class files.

## The Kotlin presentation compiler

The Kotlin presentation compiler is a separate artifact,
`org.scalameta:mtags-kotlin_2.13`. Its download, with its dependencies, is about
100 MB. Metals starts the download in the background when it indexes a `.kt`
file of the workspace for the first time. A request that needs the Kotlin
presentation compiler and comes earlier starts the download itself and waits for
it. If the download fails, Metals waits at least 5 minutes before it downloads
again.

## Build tools

A `.kt` file of the workspace gets presentation compiler features only when it
is part of a build target.

- **BSP.** Metals uses a build target that lists `scala` or `java` in its
  languages. It ignores a target that lists only `kotlin`, and a target with the
  `no-ide` tag.
- **MBT.** The `sources` globs of a namespace in `.metals/mbt.json` can match
  `.kt` files, for example `"sources": ["**"]`. The `kotlincOptions` of the
  namespace give the presentation compiler the Kotlin language settings, such as
  `-opt-in` and `-language-version`.
- **Bazel (MBT importer).** The importer reads the `rules_kotlin` targets
  `kt_jvm_library`, `kt_jvm_binary`, `kt_jvm_test` and `kt_jvm_import`, next to
  the Scala and Java rules. It ignores the `test_class` attribute of
  `kt_jvm_test` and takes the top-level classes and objects of the target's
  sources as test classes. MBT drops the abstract and sealed ones.
- **Gradle and Maven (MBT importers).** These import the source directories that
  the build reports. Kotlin source directories of these builds are untested end
  to end.

## Known limitations

- Find references skips `.kt` files.
- The outline (document symbols) of a `.kt` file is empty.
- From Java and Scala, go to definition into members and top-level functions of
  workspace Kotlin sources can need the compiled Kotlin classes on the classpath
  of the target. The default Java presentation compiler reads them only from jar
  files.
- The presentation compiler puts the sources of a target and of the targets
  that it depends on into one module, so the `internal` declarations of these
  targets are visible.
- The presentation compiler gets Kotlin compiler options only from the
  `kotlincOptions` of an MBT namespace. For the other build setups it uses the
  default options, so, for example, a call of an API that needs opt-in gets an
  opt-in error or warning while the build with `-opt-in` compiles it.
- The presentation compiler skips compiler plugins, also the ones given with
  `-Xplugin`. It sees the code that compiler plugins, kapt or KSP generate only
  when the build gives that code as sources or class files.
- The presentation compiler uses the JDK that runs Metals.
- Kotlin script files (`.kts`) are not supported yet.
- Completion of library declarations outside the explicit imports of the file
  can miss type aliases, such as `kotlin.collections.ArrayList`, and the
  top-level declarations of a file with a name like `@file:JvmName("Utils")`.
- Rename, signature help, document highlight and auto-import code actions are
  unavailable in `.kt` files.
