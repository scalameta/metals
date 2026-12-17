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
  library dependencies. Java calls a top-level Kotlin function through the JVM
  facade class of its file, for example `CollectionsKt.listOf`, and go to
  definition works there too. In workspace sources, our tests found Kotlin
  classes only (see the limits below).
- **Hover and completion** in `.kt` files come from the Kotlin presentation
  compiler.
- **Diagnostics** in `.kt` files come from the Kotlin presentation compiler
  while you type, when the `presentation-compiler-diagnostics` option is on
  (the default).

The Kotlin presentation compiler reads the Java and Kotlin sources of its build
target and of the targets that it depends on. For open files, it reads the text
in the editor, also before you save. After a target that it depends on compiles
successfully, a running Kotlin presentation compiler restarts, and its next
analysis reads the new class files.

## The Kotlin presentation compiler

The Kotlin presentation compiler uses the Kotlin Analysis API and is a separate
artifact, `org.scalameta:mtags-kotlin_2.13`. Its download, with its
dependencies, is about 100 MB. Metals starts the download in the background
when it indexes the first `.kt` file of the workspace. A request in a `.kt` file
that comes earlier starts the download itself and waits for it. If the download
fails, the next Kotlin request downloads again.

## Build tools

A `.kt` file of the workspace gets presentation compiler features only when it
is part of a build target.

- **BSP.** Metals uses a build target that lists `scala` or `java` in its
  languages. It ignores a target that lists only `kotlin`, and a target with the
  `no-ide` tag.
- **MBT.** The `sources` globs of a namespace in `.metals/mbt.json` can match
  `.kt` files, for example `"sources": ["**"]`.
- **Bazel (MBT importer).** The importer reads the `rules_kotlin` targets
  `kt_jvm_library`, `kt_jvm_binary`, `kt_jvm_test` and `kt_jvm_import`, next to
  the Scala and Java rules. It ignores the `test_class` attribute of
  `kt_jvm_test`.
- **Gradle and Maven (MBT importers).** These import the source directories that
  the build reports. Kotlin source directories of these builds are untested end
  to end.

## Known limitations

- Find references skips usages in `.kt` files.
- From Java and Scala, go to definition into workspace Kotlin sources found
  classes in our tests, and missed members and top-level functions. A fix most
  likely needs Kotlin outlines (the signatures of Kotlin sources as class
  files).
- The presentation compiler puts the sources of a target and of the targets
  that it depends on into one module, so the `internal` declarations of these
  targets are visible.
- The presentation compiler uses the default compiler options and runs without
  compiler plugins, kapt or KSP. It sees the code that these tools generate only
  when the build gives it as sources or class files.
- The presentation compiler uses the JDK that runs Metals.
- Kotlin features apply to `.kt` files only. Kotlin script files (`.kts`) get
  none of them.
- Completion of library declarations outside the explicit imports of the file
  misses type aliases, such as
  `kotlin.collections.ArrayList`, and the top-level declarations of a file that
  `@file:JvmName` gives a name without `Kt`.
- Rename, signature help, document highlight and auto-import code actions are
  unavailable in `.kt` files.
