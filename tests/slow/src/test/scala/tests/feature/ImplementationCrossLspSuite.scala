package tests.feature

import scala.meta.internal.metals.{BuildInfo => V}

import tests.BaseImplementationSuite

abstract class BaseImplementationCrossLspSuite(scala3Version: String)
    extends BaseImplementationSuite(s"implementation-cross-$scala3Version") {

  check(
    "basic-method-params",
    """|/a/src/main/scala/a/Main.scala
       |package a
       |trait LivingBeing{
       |  def sound: Int
       |  def s@@ound(times : Int): Int = 1
       |  def sound(start : Long): Int =  1
       |}
       |abstract class Animal extends LivingBeing{}
       |class Dog extends Animal{
       |  def sound = 1
       |  override def sound(times : Long) = 1
       |  override def <<sound>>(times : Int) = 1
       |}
       |class Cat extends Animal{
       |  override def <<sound>>(times : Int) = 1
       |  override def sound = 1
       |}
       |""".stripMargin,
    scalaVersion = Some(scala3Version),
  )

  check(
    "empty-pkg",
    """|/a/src/main/scala/a/Main.scala
       |trait A@@A
       |class <<B>> extends A@@A
       |""".stripMargin,
    scalaVersion = Some(scala3Version),
  )

  check(
    "self-type-intersection",
    """|/a/src/main/scala/a/Main.scala
       |trait C
       |trait A:
       |  def a@@a: Unit
       |trait B:
       | this : A & C =>
       |  override def <<aa>>: Unit = ()
       |""".stripMargin,
    scalaVersion = Some(scala3Version),
  )

}

class ImplementationCrossLspSuite
    extends BaseImplementationCrossLspSuite(V.scala3) {

  // TODO: on Scala 3.8+ (stdlib compiled with Scala 3) most stdlib
  // implementations are not found, so this only runs for 3.3
  checkSymbols(
    "seqFactory",
    """package a
      |import scala.collection.SeqFactory
      |import scala.collection.mutable
      |
      |object A extends Seq@@Factory[List] {
      |
      |  override def from[A](source: IterableOnce[A]): List[A] = ???
      |
      |  override def empty[A]: List[A] = ???
      |
      |  override def newBuilder[A]: mutable.Builder[A, List[A]] = ???
      |
      |  
      |}
      |""".stripMargin,
    """|a/A.
       |scala/collection/ClassTagSeqFactory.AnySeqDelegate#
       |scala/collection/IndexedSeq.
       |scala/collection/LinearSeq.
       |scala/collection/Seq.
       |scala/collection/SeqFactory.Delegate#
       |scala/collection/StrictOptimizedSeqFactory#
       |scala/collection/immutable/IndexedSeq.
       |scala/collection/immutable/LazyList.
       |scala/collection/immutable/LinearSeq.
       |scala/collection/immutable/List.
       |scala/collection/immutable/Queue.
       |scala/collection/immutable/Seq.
       |scala/collection/immutable/Stream.
       |scala/collection/immutable/Vector.
       |scala/collection/mutable/ArrayBuffer.
       |scala/collection/mutable/ArrayDeque.
       |scala/collection/mutable/Buffer.
       |scala/collection/mutable/IndexedBuffer.
       |scala/collection/mutable/IndexedSeq.
       |scala/collection/mutable/ListBuffer.
       |scala/collection/mutable/Queue.
       |scala/collection/mutable/Seq.
       |scala/collection/mutable/Stack.
       |scala/jdk/AnyAccumulator.
       |""".stripMargin,
    scalaVersion = V.scala3,
  )
}

class ImplementationCrossLsp39Suite
    extends BaseImplementationCrossLspSuite(V.scalaLTS39)
