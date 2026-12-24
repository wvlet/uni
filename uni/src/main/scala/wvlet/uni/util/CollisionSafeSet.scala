package wvlet.uni.util

import scala.collection.immutable.TreeSet

/**
  * Builds sets from elements in untrusted input. As with CollisionSafeMap, the set is a tree when
  * many different elements share a hash code, and building it can fail.
  */
private[uni] object CollisionSafeSet:
  def from[A](elements: scala.collection.Seq[A]): Set[A] =
    if KeyOrdering.scalaKeys.needsTree(elements.size, elements.iterator) then
      TreeSet.from(elements)(using KeyOrdering.scalaKeys.asInstanceOf[Ordering[A]])
    else
      elements.toSet

  /** A mutable java.util.Set */
  def mutableJavaSet[A](elements: scala.collection.Seq[A]): java.util.Set[A] =
    val s =
      if KeyOrdering.javaKeys.needsTree(elements.size, elements.iterator) then
        java.util.TreeSet[A](KeyOrdering.javaKeys.asInstanceOf[Ordering[A]])
      else
        java.util.HashSet[A]()
    elements.foreach(s.add(_))
    s
