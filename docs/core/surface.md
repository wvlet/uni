# Type introspection

`Surface` describes a type at compile time: its name, constructor parameters, methods, and
annotations. It needs no runtime reflection and works on the JVM, Scala.js, and Scala Native.
[Design](./design) and [Weaver](./weaver) use it to build and serialize objects.

## Basic usage

```scala
import wvlet.uni.surface.Surface

case class User(id: Long, name: String, email: Option[String])

val surface = Surface.of[User]

println(surface.name)       // "User"
println(surface.fullName)   // "com.example.User"
```

## Inspecting parameters

```scala
for param <- surface.params do
  println(s"${param.name}: ${param.surface.name}")
// id: Long
// name: String
// email: Option[String]
```

## Generic types

A `Surface` keeps the type arguments:

```scala
val listSurface = Surface.of[List[String]]
println(listSurface.name)  // "List[String]"

val mapSurface = Surface.of[Map[String, Int]]
println(mapSurface.name)   // "Map[String,Int]"
```

## Type aliases

The `Surface` of a type alias keeps the name of the alias. `dealias` gives the underlying type:

```scala
type UserId = Long

val userId = Surface.of[UserId]
println(userId.name)          // "UserId"
println(userId.dealias.name)  // "Long"
```

## Methods

`Surface.methodsOf` lists the methods of a type:

```scala
trait UserService:
  def findUser(id: Long): Option[User]
  def createUser(name: String, email: String): User

val methods = Surface.methodsOf[UserService]
for m <- methods do
  println(s"${m.name}(${m.args.map(_.name).mkString(", ")}): ${m.returnType.name}")
// createUser(name, email): User
// findUser(id): Option[User]
```

## Zero values

`Zero.zeroOf` returns the zero value of a type:

```scala
import wvlet.uni.surface.{Surface, Zero}

Zero.zeroOf(Surface.of[Int])              // 0
Zero.zeroOf(Surface.of[String])           // ""
Zero.zeroOf(Surface.of[Option[Int]])      // None
Zero.zeroOf(Surface.of[List[String]])     // Nil
Zero.zeroOf(Surface.of[Map[String, Int]]) // Map.empty
```

## Annotations

`Surface` records annotations and their literal arguments on parameters, methods, and classes
with a public constructor:

```scala reset
import scala.annotation.StaticAnnotation

class label(val value: String) extends StaticAnnotation
class required extends StaticAnnotation
class maxLength(val value: Int) extends StaticAnnotation

@label("account")
case class User(
  @required id: Long,
  @maxLength(100) name: String
)

val surface = Surface.of[User]
for param <- surface.params do
  // Check if @required is present
  val required = param.hasAnnotation("required")

// Class-level annotations, matched by simple or full name
surface.findAnnotation("label").flatMap(_.getAs[String]("value")) // Some("account")
```
