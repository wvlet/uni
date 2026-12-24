/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package wvlet.uni.surface

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/**
  * Note: This interface is the same with scala-2 Surface interface, but Scala compiler requires
  * defining Surface object in the same file, so this interface is copied.
  */
trait Surface extends Serializable:
  def rawType: Class[?]
  def typeArgs: Seq[Surface]
  def params: Seq[Parameter]
  def name: String
  def fullName: String

  def dealias: Surface = this

  def isOption: Boolean
  def isAlias: Boolean
  def isPrimitive: Boolean
  def isSeq: Boolean   = classOf[Seq[?]].isAssignableFrom(rawType)
  def isMap: Boolean   = classOf[Map[?, ?]].isAssignableFrom(rawType)
  def isArray: Boolean = this.isInstanceOf[ArraySurface]

  /**
    * True if this surface is a Scala3 enum
    */
  def isEnum: Boolean = classOf[scala.reflect.Enum].isAssignableFrom(rawType)

  def objectFactory: Option[ObjectFactory] = None

  /**
    * Surfaces of the subtypes that have fields: the public child classes of a non-generic sealed
    * trait or sealed abstract class, or the parameterized cases of an enum. Children without fields
    * (case objects) are not listed, and a child that is itself sealed lists its own subtypes.
    *
    * For a sealed type this is filled in on surfaces reached from [[Surface.methodsOf]]. Those of
    * [[Surface.of]] usually leave it empty, to keep the code generated for each call small.
    */
  def subtypes: Seq[Surface] = Seq.empty

  /**
    * Annotations on this type's class. Recorded for classes with a public constructor, and empty
    * for other surfaces
    */
  def annotations: Seq[Annotation] = Seq.empty

  /**
    * Find an annotation by its simple or fully qualified name
    */
  def findAnnotation(name: String): Option[Annotation] = annotations.find(_.is(name))

  /**
    * Check if this type's class has an annotation with the given simple or fully qualified name
    */
  def hasAnnotation(name: String): Boolean = annotations.exists(_.is(name))

  def withOuter(outer: AnyRef): Surface = this

end Surface

/**
  * Scala 3 implementation of Surface
  */
object Surface:
  private[surface] val scalaMajorVersion: Int = 3

  import scala.quoted.*

  inline def of[A]: Surface =
    ${
      CompileTimeSurfaceFactory.surfaceOf[A]
    }

  inline def methodsOf[A]: Seq[MethodSurface] =
    ${
      CompileTimeSurfaceFactory.methodsOf[A]
    }

  val surfaceCache       = ConcurrentHashMap[String, Surface]().asScala
  val methodSurfaceCache = ConcurrentHashMap[String, Seq[MethodSurface]].asScala

  def getCached(fullName: String): Surface = surfaceCache(fullName)

  /**
    * The surface that a type alias or a recursive reference stands for. Unlike `dealias`, it keeps
    * opaque types, whose values must not be treated as the type behind them, and aliases such as
    * `type IntMap[V] = Map[Int, V]`, whose target has lost its type arguments
    */
  @scala.annotation.tailrec
  private[uni] def resolve(surface: Surface): Surface =
    surface match
      case a: Alias if !a.isOpaque && !a.ref.isInstanceOf[HigherKindedTypeSurface] =>
        resolve(a.ref)
      case l: LazySurface =>
        // The name of the reference can differ from the name of the surface it stands for
        surfaceCache.get(l.fullName) match
          case Some(s) =>
            resolve(s)
          case None =>
            l
      case other =>
        other

end Surface
