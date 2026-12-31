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
package wvlet.uni.http.codegen

import wvlet.uni.http.rpc.MethodCodec
import wvlet.uni.http.rpc.RPCMethodFilter
import wvlet.uni.log.LogSupport

import java.lang.reflect.{Method, Modifier, ParameterizedType, Type, WildcardType}

/**
  * Scans compiled .class files via Java reflection to extract service trait metadata for code
  * generation. Replaces TastyServiceScanner — no scala3-tasty-inspector dependency needed.
  */
object ServiceScanner extends LogSupport:

  /**
    * Scan a service class by name and extract a ServiceDef. It has the methods that `RPCRouter`
    * serves: the public ones, with or without a body. Class files don't tell which methods of a
    * trait are `protected`, `private[x]`, or `@rpcIgnore`, so those are included too.
    *
    * @param className
    *   Fully-qualified class name (e.g., "com.example.api.UserService")
    * @param classLoader
    *   ClassLoader that can find the compiled class
    */
  def scan(className: String, classLoader: ClassLoader): ServiceDef =
    val clazz       = classLoader.loadClass(className)
    val packageName = extractPackageName(className)
    val simpleName  = clazz.getSimpleName

    val excludedNames = Set(
      // java.lang.Object / scala.Any
      "hashCode",
      "equals",
      "toString",
      "getClass",
      "notify",
      "notifyAll",
      "wait",
      "clone",
      "finalize",
      // scala.Product (case classes)
      "canEqual",
      "productArity",
      "productElement",
      "productElementName",
      "productIterator",
      "productPrefix",
      // Scala synthetic
      "$init$"
    )

    val methods =
      clazz
        .getMethods
        .filter { m =>
          val mod = m.getModifiers
          // `$` is in names that the compiler makes, such as the getter of a default argument
          !excludedNames.contains(m.getName) && !m.getName.contains('$') &&
          Modifier.isPublic(mod) && !Modifier.isStatic(mod) && !m.isBridge && !m.isSynthetic &&
          !RPCMethodFilter.isLibraryType(m.getDeclaringClass.getName)
        }
        .map(extractMethodDef(_, className))
        .toSeq

    ServiceDef(packageName, simpleName, methods)

  end scan

  private def extractPackageName(className: String): String =
    val lastDot = className.lastIndexOf('.')
    if lastDot >= 0 then
      className.substring(0, lastDot)
    else
      ""

  private def extractMethodDef(m: Method, serviceFullName: String): MethodDef =
    val params = m
      .getParameters
      .toSeq
      .filterNot(p => MethodCodec.isServerProvidedType(p.getType))
      .map { p =>
        ParamDef(
          name = p.getName,
          typeName = typeToTypeRef(p.getParameterizedType),
          hasDefault = false,
          isOption = classOf[Option[?]].isAssignableFrom(p.getType)
        )
      }

    MethodDef(
      name = m.getName,
      httpMethod = "POST",
      path = s"/${serviceFullName}/${m.getName}",
      params = params,
      returnType = typeToTypeRef(m.getGenericReturnType),
      isRPC = true
    )

  end extractMethodDef

  /**
    * Read a type with its type arguments from the generic signature Scala writes into class files.
    * Scala erases primitive type arguments (`Rx[Int]`) to `Object`, which renders as `Any`.
    */
  private def typeToTypeRef(t: Type): TypeRef =
    t match
      case c: Class[?] =>
        classToTypeRef(c)
      case p: ParameterizedType =>
        typeToTypeRef(p.getRawType).copy(typeArgs =
          p.getActualTypeArguments.toSeq.map(typeToTypeRef)
        )
      case w: WildcardType =>
        w.getUpperBounds.headOption.map(typeToTypeRef).getOrElse(TypeRef.Any)
      case _ =>
        // A type variable or generic array; the generated code can't name it
        TypeRef.Any

  private def classToTypeRef(clazz: Class[?]): TypeRef =
    val fullName =
      clazz.getName match
        case "void" | "scala.runtime.BoxedUnit" =>
          "scala.Unit"
        case "java.lang.Object" =>
          "scala.Any"
        case "int" =>
          "scala.Int"
        case "long" =>
          "scala.Long"
        case "double" =>
          "scala.Double"
        case "float" =>
          "scala.Float"
        case "boolean" =>
          "scala.Boolean"
        case "byte" =>
          "scala.Byte"
        case "short" =>
          "scala.Short"
        case "char" =>
          "scala.Char"
        case other =>
          other

    val shortName = fullName.split('.').last
    TypeRef(fullName, shortName)

end ServiceScanner
