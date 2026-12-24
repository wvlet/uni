package wvlet.uni.surface

import java.util.concurrent.atomic.AtomicInteger
import scala.annotation.tailrec
import scala.collection.immutable.ListMap
import scala.quoted.*
import scala.reflect.ClassTag

private[surface] object CompileTimeSurfaceFactory:

  type SurfaceMatcher = PartialFunction[Type[?], Expr[Surface]]

  def surfaceOf[A](using tpe: Type[A], quotes: Quotes): Expr[Surface] =
    import quotes.*
    import quotes.reflect.*

    val f = CompileTimeSurfaceFactory(using quotes)
    f.withInstanceSurfaces(f.surfaceOf(tpe))

  def methodsOf[A](using tpe: Type[A], quotes: Quotes): Expr[Seq[MethodSurface]] =
    import quotes.reflect.*
    val f      = new CompileTimeSurfaceFactory(using quotes)
    val result = f.withInstanceSurfaces(f.methodsOf(tpe))
    // Use full type name including type arguments for correct caching of generic types
    val fullTypeName = f.fullTypeNameOf(tpe)
    if f.hasInstanceTypes then
      // Another instance has types of the same names
      result
    else
      // Wrap with cache lookup to avoid creating new MethodSurface instances on every call
      '{
        Surface
          .methodSurfaceCache
          .getOrElseUpdate(
            ${
              Expr(fullTypeName)
            },
            ${
              result
            }
          )
      }

end CompileTimeSurfaceFactory

// TODO: Refactor CompileTimeSurfaceFactory into smaller, more focused classes or modules
private[surface] class CompileTimeSurfaceFactory[Q <: Quotes](using quotes: Q):
  import quotes.*
  import quotes.reflect.*
  import quotes.*
  import quotes.reflect.*

  def fullTypeNameOf(t: Type[?]): String = fullTypeNameOf(TypeRepr.of(using t))

  private def fullTypeNameOf(t: TypeRepr): String =
    def sanitize(symbol: Symbol): String =
      val nameParts: List[String] =
        symbol.fullName.split("\\.").toList match
          case "scala" :: "Predef$" :: tail =>
            tail
          case "scala" :: "collection" :: "immutable" :: tail =>
            tail
          case "scala" :: nme :: Nil =>
            List(nme)
          case other =>
            other
      nameParts
        .mkString(".")
        .stripSuffix("$")
        .replaceAll("\\.package\\$", ".")
        .replaceAll("\\$+", ".")
        .replaceAll("\\.\\.", ".")
    t match
      case a: AppliedType if a.args.nonEmpty =>
        s"${sanitize(a.typeSymbol)}[${a.args.map(pt => fullTypeNameOf(pt.asType)).mkString(",")}]"
      case other =>
        sanitize(other.typeSymbol)

  private type Factory = PartialFunction[TypeRepr, Expr[Surface]]

  def surfaceOf(tpe: Type[?]): Expr[Surface] = surfaceOf(TypeRepr.of(using tpe))

  private var observedSurfaceCount = new AtomicInteger(0)
  private var seen                 = ListMap[TypeRepr, Int]()
  private val memo                 = scala.collection.mutable.Map[TypeRepr, Expr[Surface]]()
  private val lazySurface          = scala.collection.mutable.Set[TypeRepr]()

  // Each type nested in an instance has an id in the InstanceSurfaces of this expansion
  private val instanceTypes    = scala.collection.mutable.LinkedHashMap[TypeRepr, Int]()
  private val instanceSurfaces = Symbol.newVal(
    Symbol.spliceOwner,
    "instanceSurfaces",
    TypeRepr.of[InstanceSurfaces],
    Flags.EmptyFlags,
    Symbol.noSymbol
  )

  private var instanceSurfacesUses = 0

  private def instanceSurfacesRef: Expr[InstanceSurfaces] =
    instanceSurfacesUses += 1
    Ref(instanceSurfaces).asExprOf[InstanceSurfaces]

  def hasInstanceTypes: Boolean = instanceTypes.nonEmpty

  /** Defines the InstanceSurfaces that the generated code refers to */
  def withInstanceSurfaces[A: Type](expr: Expr[A]): Expr[A] =
    if instanceSurfacesUses > 0 then
      val init =
        '{
          InstanceSurfaces()
        }.asTerm.changeOwner(instanceSurfaces)
      Block(List(ValDef(instanceSurfaces, Some(init))), expr.asTerm).asExprOf[A]
    else
      expr

  /** Whether the type, or one of its type arguments, is nested in an instance */
  private def dependsOnInstance(t: TypeRepr): Boolean =
    t match
      case AppliedType(tycon, args) =>
        dependsOnInstance(tycon) || args.exists(dependsOnInstance)
      case AnnotatedType(underlying, _) =>
        dependsOnInstance(underlying)
      case Refinement(parent, _, _) =>
        dependsOnInstance(parent)
      case t: AndOrType =>
        dependsOnInstance(t.left) || dependsOnInstance(t.right)
      case _: TypeBounds | _: TypeLambda | _: ParamRef =>
        false
      case _ =>
        val s = t.typeSymbol
        !s.isTypeParam && isNestedInInstance(s) || {
          val target = t.dealias
          target != t && dependsOnInstance(target)
        }

  private def surfaceOf(t: TypeRepr, useVarRef: Boolean = true): Expr[Surface] =
    if !instanceTypes.contains(t) && dependsOnInstance(t) then
      instanceTypes += t -> instanceTypes.size

    def buildLazySurface: Expr[Surface] =
      instanceTypes.get(t) match
        case Some(id) =>
          '{
            InstanceLazySurface(
              ${
                clsOf(t)
              },
              ${
                Expr(fullTypeNameOf(t))
              },
              ${
                Expr(id)
              },
              $instanceSurfacesRef
            )
          }
        case None =>
          buildCachedLazySurface

    def buildCachedLazySurface: Expr[Surface] =
      '{
        LazySurface(
          ${
            clsOf(t)
          },
          ${
            Expr(fullTypeNameOf(t))
          }
        )
      }

    if useVarRef && surfaceToVar.contains(t) then
      if lazySurface.contains(t) then
        buildLazySurface
      else
        Ref(surfaceToVar(t)).asExprOf[Surface]
    else if seen.contains(t) then
      if memo.contains(t) then
        memo(t)
      else
        lazySurface += t
        buildLazySurface
    else
      seen += t -> observedSurfaceCount.getAndIncrement()
      // For debugging
      // println(s"[${typeNameOf(t)}]\n  ${t}\nfull type name: ${fullTypeNameOf(t)}\nclass: ${t.getClass}")
      val usesBefore = instanceSurfacesUses
      val generator  = factory.andThen { expr =>
        if !lazySurface.contains(t) then
          // Generate the surface code without using the cache
          expr
        else if instanceTypes.contains(t) then
          '{
            $instanceSurfacesRef.getOrElseUpdate(
              ${
                Expr(instanceTypes(t))
              },
              $expr
            )
          }
        else
          // Need to cache the recursive Surface to be referenced in a LazySurface
          val cacheKey =
            if typeNameOf(t) == "scala.Any" then
              t match
                case ParamRef(TypeLambda(typeNames, _, _), _) =>
                  // Distinguish scala.Any and type bounds (such as _)
                  s"${fullTypeNameOf(t)} for ${t}"
                case TypeBounds(_, _) =>
                  // This ensures different cache key for each Type Parameter (such as T and U).
                  // This is required because fullTypeNameOf of every Type Parameters is `scala.Any`.
                  s"${fullTypeNameOf(t)} for ${t}"
                case _ =>
                  fullTypeNameOf(t)
            else
              fullTypeNameOf(t)
          val key = Literal(StringConstant(cacheKey)).asExprOf[String]
          // methodsOf replaces a surface that Surface.of cached without its subtypes. The code of
          // this surface may also be the only one that fills InstanceSurfaces
          val replace = Expr(collectSubtypes || instanceSurfacesUses > usesBefore)
          '{
            if ${
                replace
              } ||
              !Surface
                .surfaceCache
                .contains(
                  ${
                    key
                  }
                )
            then
              Surface.surfaceCache +=
                ${
                  key
                } ->
                  ${
                    expr
                  }
            Surface
              .surfaceCache
              .apply(
                ${
                  key
                }
              )
          }
      }
      val surface = generator(t)
      memo += (t -> surface)
      surface

    end if

  end surfaceOf

  private def factory: Factory =
    taggedTypeFactory orElse andOrTypeFactory orElse aliasFactory orElse
      higherKindedTypeFactory orElse primitiveTypeFactory orElse arrayFactory orElse
      optionFactory orElse tupleFactory orElse javaUtilFactory orElse javaEnumFactory orElse
      exisitentialTypeFactory orElse genericTypeWithConstructorFactory orElse genericTypeFactory

  private def primitiveTypeFactory: Factory = {
    case t if t =:= TypeRepr.of[String] =>
      '{
        Primitive.String
      }
    case t if t =:= TypeRepr.of[Boolean] =>
      '{
        Primitive.Boolean
      }
    case t if t =:= TypeRepr.of[Int] =>
      '{
        Primitive.Int
      }
    case t if t =:= TypeRepr.of[Long] =>
      '{
        Primitive.Long
      }
    case t if t =:= TypeRepr.of[Float] =>
      '{
        Primitive.Float
      }
    case t if t =:= TypeRepr.of[Double] =>
      '{
        Primitive.Double
      }
    case t if t =:= TypeRepr.of[Short] =>
      '{
        Primitive.Short
      }
    case t if t =:= TypeRepr.of[Byte] =>
      '{
        Primitive.Byte
      }
    case t if t =:= TypeRepr.of[Char] =>
      '{
        Primitive.Char
      }
    case t if t =:= TypeRepr.of[Unit] =>
      '{
        Primitive.Unit
      }
    case t if t =:= TypeRepr.of[BigInt] =>
      '{
        Primitive.BigInt
      }
    case t if t =:= TypeRepr.of[java.math.BigInteger] =>
      '{
        Primitive.BigInteger
      }
  }

  private def typeNameOf(t: TypeRepr): String = t
    .typeSymbol
    .fullName
    .stripSuffix("$")
    .replaceAll("\\.package\\$", ".")
    .replaceAll("\\$+", ".")

  private def isTaggedType(t: TypeRepr): Boolean = typeNameOf(t).startsWith(
    "wvlet.uni.surface.tag."
  )

  private def taggedTypeFactory: Factory = {
    case a: AppliedType if a.args.length == 2 && isTaggedType(a) =>
      '{
        TaggedSurface(
          ${
            surfaceOf(a.args(0))
          },
          ${
            surfaceOf(a.args(1))
          }
        )
      }
  }

  private def belongsToScalaDefault(t: TypeRepr): Boolean =
    val scalaDefaultPackages = Seq("scala.", "scala.Predef$.", "scala.util.")
    val nme                  = t.typeSymbol.fullName
    scalaDefaultPackages.exists(p => nme.startsWith(p))

  private def andOrTypeFactory: Factory = {
    case t: AndType =>
      '{
        IntersectionSurface(
          ${
            surfaceOf(t.left)
          },
          ${
            surfaceOf(t.right)
          }
        )
      }
    case t: OrType =>
      '{
        UnionSurface(
          ${
            surfaceOf(t.left)
          },
          ${
            surfaceOf(t.right)
          }
        )
      }
  }

  private def extractSymbol(t: TypeRepr): Expr[Surface] =
    // t.dealias may not dealias the refernced type for path dependent types,
    // so extracting the dealiased type from the type definition in the owner
    val symbolInOwner = t
      .typeSymbol
      .maybeOwner
      .declarations
      // An object can have the same name
      .find(s => s.isType && s.name == t.typeSymbol.name)
    symbolInOwner.map(_.typeRef.dealias) match
      case Some(_: TypeLambda) if canExpand(t) =>
        // `type Grid[A] = List[List[A]]`: Grid[Int] stands for List[List[Int]]
        expandingAliases = t.typeSymbol :: expandingAliases
        try surfaceOf(t.dealias)
        finally expandingAliases = expandingAliases.tail
      case Some(tpe) =>
        surfaceOf(seenFromOuterOf(t, tpe))
      case _ =>
        val dealiased = t.dealias
        if t != dealiased then
          surfaceOf(dealiased)
        else
          surfaceOf(t.simplified)

  // The aliases with type arguments whose surfaces are being generated, innermost first
  private var expandingAliases: List[Symbol] = Nil

  private def canExpand(t: TypeRepr): Boolean =
    hasPlainTypeArgs(t) && !reachesOpaqueType(t) && t.dealias.typeSymbol != t.typeSymbol &&
      // A type can grow at each step: `type Wrap[A] = Nest[List[A]]` in a field of Nest[A]
      expandingAliases.count(_ == t.typeSymbol) < 8

  private def hasPlainTypeArgs(t: TypeRepr): Boolean =
    t.typeArgs.nonEmpty &&
      t.typeArgs
        .forall {
          case _: TypeBounds | _: TypeLambda =>
            false
          case _ =>
            true
        }

  private def isOpaqueType(t: TypeRepr): Boolean = t.typeSymbol.typeRef.isOpaqueAlias

  /** Whether the names that lead from an alias to its target include an opaque type */
  @scala.annotation.tailrec
  private def reachesOpaqueType(t: TypeRepr): Boolean =
    t match
      case AppliedType(tycon, _) =>
        reachesOpaqueType(tycon)
      case AnnotatedType(underlying, _) =>
        reachesOpaqueType(underlying)
      case Refinement(parent, _, _) =>
        reachesOpaqueType(parent)
      case r: TermRef =>
        reachesOpaqueType(r.widen)
      case r: TypeRef if isOpaqueType(r) =>
        true
      case r: TypeRef if r.typeSymbol.isAliasType =>
        reachesOpaqueType(r.translucentSuperType)
      case l: TypeLambda =>
        reachesOpaqueType(l.resType)
      case _ =>
        false

  private def aliasFactory: Factory = {
    case t
        if isOpaqueType(t) ||
          (t.typeSymbol.isType && t.typeSymbol.isAliasType && !belongsToScalaDefault(t)) =>
      val inner    = extractSymbol(t)
      val name     = Expr(t.typeSymbol.name)
      val fullName = Expr(fullTypeNameOf(t))
      if reachesOpaqueType(t) then
        '{
          OpaqueAlias($name, $fullName, $inner)
        }
      else
        '{
          Alias($name, $fullName, $inner)
        }
  }

  private def higherKindedTypeFactory: Factory = {
    case h: TypeLambda =>
      val name     = h.typeSymbol.name
      val fullName = fullTypeNameOf(h)
      val inner    = surfaceOf(h.resType)

      val len    = h.paramNames.size
      val params = (0 until len).map { i =>
        h.param(i)
      }
      val args = params.map(surfaceOf(_))
      '{
        HigherKindedTypeSurface(
          ${
            Expr(name)
          },
          ${
            Expr(fullName)
          },
          ${
            inner
          },
          ${
            Expr.ofSeq(args)
          }
        )
      }
    case a @ AppliedType if a.typeSymbol.name.contains("$") =>
      '{
        ExistentialType
      }
    case a: AppliedType if !a.typeSymbol.isClassDef =>
      val name     = a.typeSymbol.name
      val fullName = fullTypeNameOf(a)
      val args     = a.args.map(surfaceOf(_))
      // TODO support type erasure instead of using AnyRefSurface
      '{
        HigherKindedTypeSurface(
          ${
            Expr(name)
          },
          ${
            Expr(fullName)
          },
          AnyRefSurface,
          ${
            Expr.ofSeq(args)
          }
        )
      }
    case p @ ParamRef(TypeLambda(typeNames, _, _), _) =>
      val name     = typeNames.mkString(",")
      val fullName = fullTypeNameOf(p)
      '{
        HigherKindedTypeSurface(
          ${
            Expr(name)
          },
          ${
            Expr(fullName)
          },
          AnyRefSurface,
          Seq.empty
        )
      }
  }

  private def typeArgsOf(t: TypeRepr): List[TypeRepr] =
    t match
      case a: AppliedType =>
        a.args
      case other =>
        List.empty

  private def elementTypeSurfaceOf(t: TypeRepr): Expr[Surface] =
    typeArgsOf(t).map(surfaceOf(_)).headOption match
      case Some(expr) =>
        expr
      case None =>
        // FIXME: Is this right ?
        '{
          AnyRefSurface
        }

  private def arrayFactory: Factory = {
    case t if typeNameOf(t) == "scala.Array" =>
      '{
        ArraySurface(
          ${
            clsOf(t)
          },
          ${
            elementTypeSurfaceOf(t)
          }
        )
      }
  }

  private def optionFactory: Factory = {
    case t if typeNameOf(t) == "scala.Option" =>
      '{
        OptionSurface(
          ${
            clsOf(t)
          },
          ${
            elementTypeSurfaceOf(t)
          }
        )
      }
  }

  private def tupleFactory: Factory = {
    case t if t <:< TypeRepr.of[Product] && typeNameOf(t).startsWith("scala.Tuple") =>
      val paramTypes = typeArgsOf(t).map(surfaceOf(_))
      '{
        new TupleSurface(
          ${
            clsOf(t)
          },
          ${
            Expr.ofSeq(paramTypes)
          }.toIndexedSeq
        )
      }
  }

  private def javaUtilFactory: Factory = {
    // For common Java classes, stop with this rule so as not to extract internal parameters
    case t
        if t =:= TypeRepr.of[java.io.File] || t =:= TypeRepr.of[java.util.Date] ||
          t =:= TypeRepr.of[java.time.temporal.Temporal] =>
      newGenericSurfaceOf(t)
  }

  private def isEnum(t: TypeRepr): Boolean = t
    .baseClasses
    .exists(x => x.fullName.startsWith("java.lang.Enum"))

  private def javaEnumFactory: Factory = {
    case t if isEnum(t) =>
      '{
        JavaEnumSurface(
          ${
            clsOf(t)
          }
        )
      }
  }

  private def exisitentialTypeFactory: Factory = {
    case t: TypeBounds if t.hi =:= TypeRepr.of[Any] =>
      // TODO Represent low/hi bounds
      '{
        ExistentialType
      }
  }

  private def clsOf(t: TypeRepr): Expr[Class[?]] = Literal(ClassOfConstant(t))
    .asExpr
    .asInstanceOf[Expr[Class[?]]]

  private def newGenericSurfaceOf(t: TypeRepr): Expr[Surface] =
    '{
      new GenericSurface(
        ${
          clsOf(t)
        }
      )
    }

  private def genericTypeWithConstructorFactory: Factory = {
    case t
        if !t.typeSymbol.flags.is(Flags.Abstract) && !t.typeSymbol.flags.is(Flags.Trait) &&
          Option(t.typeSymbol.primaryConstructor).exists { p =>
            p.exists && !p.flags.is(Flags.Private) && !p.flags.is(Flags.Protected) &&
            p.privateWithin.isEmpty && p.paramSymss.nonEmpty
          } =>
      val typeArgs     = typeArgsOf(t.simplified).map(surfaceOf(_))
      val methodParams = constructorParametersOf(t)
      // val isStatic     = !t.typeSymbol.flags.is(Flags.Local)
      val factory =
        createObjectFactoryOf(t) match
          case Some(x) =>
            '{
              Some(
                ${
                  x
                }
              )
            }
          case None =>
            '{
              None
            }

      '{
        new GenericSurface(
          ${
            clsOf(t)
          },
          ${
            Expr.ofSeq(typeArgs)
          }.toIndexedSeq,
          params =
            ${
              methodParams
            },
          objectFactory =
            ${
              factory
            },
          annotations =
            ${
              classAnnotationsOf(t.typeSymbol)
            }
        )
      }
  }

  // Build a table for resolving type parameters, e.g., class MyClass[A, B]  -> Map("A" -> TypeRepr, "B" -> TypeRepr)
  private def typeMappingTable(t: TypeRepr, method: Symbol): Map[String, TypeRepr] =
    val classTypeParams               = t.typeSymbol.typeMembers.filter(_.isTypeParam)
    val classTypeArgs: List[TypeRepr] =
      t match
        case a: AppliedType =>
          a.args
        case _ =>
          List.empty[TypeRepr]

    (classTypeParams zip classTypeArgs)
      .map { (paramType, argType) =>
        paramType.name -> argType
      }
      .toMap[String, TypeRepr]

  // Get a constructor with its generic types are resolved
  private def getResolvedConstructorOf(t: TypeRepr): Option[Term] =
    val ts = t.typeSymbol
    ts.primaryConstructor match
      case pc if pc == Symbol.noSymbol =>
        None
      case pc =>
        // val cstr = Select.apply(New(TypeIdent(ts)), "<init>")
        val cstr = New(Inferred(t)).select(pc)
        if ts.typeMembers.isEmpty then
          Some(cstr)
        else
          val lookupTable = typeMappingTable(t, pc)
          // println(s"--- ${lookupTable}")
          val typeArgs = pc
            .paramSymss
            .headOption
            .getOrElse(List.empty)
            .filter(_.isTypeParam)
            .map { p =>
              lookupTable.getOrElse(p.name, TypeRepr.of[AnyRef])
            }
          Some(cstr.appliedToTypes(typeArgs))

  private def createObjectFactoryOf(targetType: TypeRepr): Option[Expr[ObjectFactory]] =
    val ts    = targetType.typeSymbol
    val flags = ts.flags
    if flags.is(Flags.Abstract) || flags.is(Flags.Module) || hasAbstractMethods(targetType) ||
      isPathDependentType(targetType) || isOutOfReach(targetType)
    then
      None
    else
      getResolvedConstructorOf(targetType).map { cstr =>
        val argListList = methodArgsOf(targetType, ts.primaryConstructor)
        val newClassFn  = Lambda(
          owner = Symbol.spliceOwner,
          tpe = MethodType(List("args"))(_ => List(TypeRepr.of[Seq[Any]]), _ => TypeRepr.of[Any]),
          rhsFn =
            (sym: Symbol, paramRefs: List[Tree]) =>
              val args  = paramRefs.head.asExprOf[Seq[Any]].asTerm
              var index = 0
              val fn    =
                argListList.foldLeft[Term](cstr) { (prev, argList) =>
                  val argExtractors = argList.map { a =>
                    // args(i+1)
                    val extracted = Select
                      .unique(args, "apply")
                      .appliedTo(Literal(IntConstant(index)))
                    index += 1
                    // classOf[A].cast(args(i+1))
                    clsCast(extracted, a.tpe)
                  }
                  Apply(prev, argExtractors.toList)
                }
              // println(s"== ${fn.show}")
              fn.changeOwner(sym)
        )
        val expr =
          '{
            ObjectFactory.newFactory(
              ${
                newClassFn.asExprOf[Seq[Any] => Any]
              }
            )
          }
        expr
      }

    end if

  end createObjectFactoryOf

  private def hasAbstractMethods(t: TypeRepr): Boolean = t
    .typeSymbol
    .methodMembers
    .exists(_.flags.is(Flags.Abstract))

  private def isPathDependentType(t: TypeRepr): Boolean =
    !t.typeSymbol.flags.is(Flags.JavaStatic) && (
      t match
        case t: TypeBounds =>
          true
        case _ =>
          false
    )

  /** Whether a class instance holds the class, directly or through objects */
  private def isNestedInInstance(s: Symbol): Boolean =
    val owner = s.maybeOwner
    !owner.isNoSymbol && owner.isClassDef && !owner.flags.is(Flags.Package) &&
    (!owner.flags.is(Flags.Module) || isNestedInInstance(owner))

  /** The class whose instance holds `s`. The generated code may be inside it, and can use `this` */
  private def isInsideOuterOf(s: Symbol): Boolean = ownersOf(s.owner)
    .find(!_.flags.is(Flags.Module))
    .exists(outer => ownersOf(Symbol.spliceOwner).contains(outer))

  private def ownersOf(s: Symbol): Iterator[Symbol] = Iterator
    .iterate(s)(_.maybeOwner)
    .takeWhile(!_.isNoSymbol)

  /** The instance that holds the class, such as `outer.type` for `outer.Inner[Int]` */
  private def outerTypeOf(t: TypeRepr): Option[TypeRepr] =
    t match
      case AppliedType(tycon, _) =>
        outerTypeOf(tycon)
      case AnnotatedType(underlying, _) =>
        outerTypeOf(underlying)
      case Refinement(parent, _, _) =>
        outerTypeOf(parent)
      case ref: TermRef =>
        outerTypeOf(ref.widen)
      case TypeRef(prefix, _) =>
        Some(prefix)
      case _ =>
        None

  /** The code that refers to an instance, unless its type names no reachable one: `Outer#Inner` */
  private def pathOf(t: TypeRepr): Option[Term] =
    t match
      case ThisType(tpe) if ownersOf(Symbol.spliceOwner).contains(tpe.typeSymbol) =>
        Some(This(tpe.typeSymbol))
      case ref @ TermRef(prefix, _) =>
        val s = ref.termSymbol
        if isNestedInInstance(s) then
          pathOf(prefix).map(_.select(s))
        else
          // Not a parameter of another method
          val isLocal = !s.owner.isClassDef
          Option.when(!isLocal || ownersOf(Symbol.spliceOwner).contains(s.owner))(Ref(s))
      case _ =>
        None

  private def outerOf(t: TypeRepr): Option[Term] = outerTypeOf(t).flatMap(pathOf)

  private def isOutOfReach(t: TypeRepr): Boolean =
    isNestedInInstance(t.typeSymbol) && outerOf(t).isEmpty && !isInsideOuterOf(t.typeSymbol)

  private def companionOf(t: TypeRepr): Option[Term] =
    val companion = t.typeSymbol.companionModule
    if isNestedInInstance(t.typeSymbol) then
      outerOf(t)
        .map(_.select(companion))
        .orElse(Option.when(isInsideOuterOf(t.typeSymbol))(Ref(companion)))
    else
      Some(Ref(companion))

  /**
    * A type declared in the class that holds `t`, as seen from the instance of `t`: `this.Item` in
    * a field of `outer.Order` becomes `outer.Item`
    */
  private def seenFromOuterOf(t: TypeRepr, declared: TypeRepr): TypeRepr =
    /** The instance of `cls` around a class whose owner is `owner`, held by `outer` */
    @tailrec
    def instanceOf(cls: Symbol, outer: TypeRepr, owner: Symbol): Option[TypeRepr] =
      outer match
        case _: TermRef | _: ThisType if owner.isClassDef =>
          if cls.typeRef.baseClasses.contains(owner) then
            Some(outer)
          else
            outerTypeOf(outer.baseType(owner)) match
              case Some(next) =>
                instanceOf(cls, next, owner.owner)
              case None =>
                None
        case _ =>
          None

    def rebind(tpe: TypeRepr, outer: TypeRepr): TypeRepr =
      tpe match
        case AppliedType(tycon, args) =>
          rebind(tycon, outer).appliedTo(args.map(rebind(_, outer)))
        case TypeRef(ThisType(cls), _) =>
          instanceOf(cls.typeSymbol, outer, t.typeSymbol.owner).fold(tpe)(_.select(tpe.typeSymbol))
        case _ =>
          tpe

    outerTypeOf(t) match
      case Some(outer) if isNestedInInstance(t.typeSymbol) =>
        rebind(declared, outer)
      case _ =>
        declared

  end seenFromOuterOf

  private def requiredCompanionOf(t: TypeRepr): Term = companionOf(t).getOrElse {
    val name  = t.typeSymbol.name
    val outer = t.typeSymbol.owner.name
    report.errorAndAbort(
      s"No Surface for ${t.show}: ${name} is nested in ${outer}, so it needs an instance of it. " +
        s"Use a type such as outer.${name}, where outer is a val."
    )
  }

  private def isScalaEnum(t: TypeRepr): Boolean =
    t <:< TypeRepr.of[scala.reflect.Enum] && !(t =:= TypeRepr.of[Nothing])

  /**
    * The type of an enum's parameterized case, with the type arguments of `enumType` applied, e.g.
    * `Just[Int]` for `Maybe[Int]`. None when those don't determine the arguments of the case.
    */
  private def enumCaseTypeOf(enumType: TypeRepr, enumCase: Symbol): Option[TypeRepr] =
    val params = enumCase.typeMembers.filter(_.isTypeParam)
    // For an enum nested in an instance, `enumCase.typeRef` would lose the instance
    val caseType =
      if isNestedInInstance(enumType.typeSymbol) then
        requiredCompanionOf(enumType).tpe.select(enumCase)
      else
        enumCase.typeRef
    if params.isEmpty then
      Some(caseType)
    else
      val bound = typeArgsOf(enumCase.typeRef.baseType(enumType.typeSymbol)).zip(
        typeArgsOf(enumType)
      )
      // The enum may fix the same parameter twice, as in `extends P[X, X]`
      val args = params.flatMap { p =>
        bound.collect {
          case (q, arg) if q.typeSymbol == p =>
            arg
        } match
          case arg :: rest if rest.forall(_ =:= arg) =>
            Some(arg)
          case _ =>
            None
      }
      Option.when(args.size == params.size)(caseType.appliedTo(args))

  /**
    * Whether the generated code can list the cases of a generic enum. Otherwise the enum keeps a
    * plain surface.
    */
  private def isResolvableEnum(t: AppliedType): Boolean =
    val enumSymbol = t.typeSymbol
    // Not a wildcard, or a type constructor such as `Option` (or an alias of one) for `F[_]`
    def isSimple(arg: TypeRepr): Boolean =
      arg.dealias match
        case _: TypeBounds | _: TypeLambda =>
          false
        case _: AppliedType =>
          true
        case other =>
          !isGeneric(other.typeSymbol)
    def hasTypeParam(tpe: TypeRepr): Boolean =
      tpe match
        case a: AppliedType =>
          a.args.exists(hasTypeParam)
        case other =>
          other.typeSymbol.isTypeParam
    // A field such as `Nest[List[A]]` in `Nest[A]` needs ever larger types
    def growsWithoutEnd(field: TypeRepr): Boolean =
      field match
        case a: AppliedType =>
          a.args.exists(growsWithoutEnd) || (
            a.typeSymbol == enumSymbol &&
              a.args
                .exists {
                  case arg: AppliedType =>
                    hasTypeParam(arg)
                  case _ =>
                    false
                }
          )
        case _ =>
          false
    isScalaEnum(t) && isReachable(t, enumSymbol) && t.args.forall(isSimple) &&
    enumSymbol.children.nonEmpty &&
    // Enums can also grow through other types, which only the depth shows
    expandingEnums.count(_ == enumSymbol) < 8 &&
    enumSymbol
      .children
      .forall { c =>
        c.isTerm || (
          isReachable(t, c) && enumCaseTypeOf(t, c).isDefined &&
            !c.caseFields.exists(f => growsWithoutEnd(c.typeRef.memberType(f)))
        )
      }

  end isResolvableEnum

  // The generic enums whose surfaces are being generated, innermost first
  private var expandingEnums: List[Symbol] = Nil

  private def genericEnumSurfaceOf(t: AppliedType): Expr[Surface] =
    expandingEnums = t.typeSymbol :: expandingEnums
    try enumSurfaceOf(t, t.args)
    finally expandingEnums = expandingEnums.tail

  private def enumSurfaceOf(t: TypeRepr, typeArgs: List[TypeRepr]): Expr[Surface] =
    /**
      * Build a code for finding Enum instance from an input string value: {{ (cl: Class[?], s:
      * String) => Try(EnumType.valueOf(s)).toOption }}
      */
    val enumType   = t.typeSymbol.companionModule
    val companion  = requiredCompanionOf(t)
    lazy val newFn = Lambda(
      owner = Symbol.spliceOwner,
      tpe =
        MethodType(List("cl", "s"))(
          _ => List(TypeRepr.of[Class[?]], TypeRepr.of[String]),
          _ => TypeRepr.of[Option[Any]]
        ),
      rhsFn =
        (sym: Symbol, paramRefs: List[Tree]) =>
          val strVarRef  = paramRefs(1).asExprOf[String].asTerm
          val expr: Term = Select
            .unique(Apply(Select.unique(companion, "valueOf"), List(strVarRef)), "asInstanceOf")
            .appliedToType(TypeRepr.of[Any])
          val expr2 =
            (
              '{
                scala
                  .util
                  .Try(
                    ${
                      expr.asExprOf[Any]
                    }
                  )
                  .toOption
              }
            ).asExprOf[Option[Any]].asTerm
          expr2.changeOwner(sym)
    )
    val hasValueOf      = enumType.methodMember("valueOf").nonEmpty
    val stringExtractor =
      if hasValueOf then
        newFn.asExprOf[(Class[?], String) => Option[Any]]
      else
        // An enum with a parameterized case (e.g., `case Other(code: Int)`) gets no synthesized
        // `valueOf`, so look up its singleton cases by name instead
        val cases = t
          .typeSymbol
          .children
          .filter(_.isTerm)
          .map { c =>
            '{
              (
                ${
                  Expr(c.name)
                },
                ${
                  companion.select(c).asExprOf[Any]
                }
              )
            }
          }
        '{
          val m = Map[String, Any](
            ${
              Varargs(cases)
            }*
          )
          (_: Class[?], s: String) => m.get(s)
        }

    // List every case of an enum with a parameterized case, so runtime codecs can encode the
    // case fields. Enums whose cases are all singletons keep an empty list and encode as strings.
    val cases: Expr[Seq[EnumCase]] =
      if hasValueOf || (typeArgs.isEmpty && isGeneric(t.typeSymbol)) then
        '{
          Seq.empty
        }
      else
        val entries = t
          .typeSymbol
          .children
          .map { c =>
            val name = Expr(c.name)
            if c.isTerm then
              '{
                EnumCase.Singleton(
                  $name,
                  ${
                    companion.select(c).asExprOf[Any]
                  }
                )
              }
            else
              '{
                EnumCase.Parameterized(
                  $name,
                  ${
                    surfaceOf(enumCaseTypeOf(t, c).get)
                  }
                )
              }
          }
        '{
          Seq(
            ${
              Varargs(entries)
            }*
          )
        }

    '{
      EnumSurface(
        ${
          clsOf(t)
        },
        ${
          stringExtractor
        },
        $cases,
        ${
          Expr.ofSeq(typeArgs.map(surfaceOf(_)))
        }
      )
    }

  end enumSurfaceOf

  private def genericTypeFactory: Factory = {
    case t if t =:= TypeRepr.of[Any] =>
      '{
        Alias("Any", "scala.Any", AnyRefSurface)
      }
    case a: AppliedType if isResolvableEnum(a) =>
      genericEnumSurfaceOf(a)
    case a: AppliedType =>
      val typeArgs = a.args.map(surfaceOf(_))
      '{
        new GenericSurface(
          ${
            clsOf(a)
          },
          typeArgs =
            ${
              Expr.ofSeq(typeArgs)
            }.toIndexedSeq
        )
      }
    // special treatment for type Foo = Foo[Buz]
    case TypeBounds(a1: AppliedType, a2: AppliedType) if a1 == a2 =>
      val typeArgs = a1.args.map(surfaceOf(_))
      '{
        new GenericSurface(
          ${
            clsOf(a1)
          },
          typeArgs =
            ${
              Expr.ofSeq(typeArgs)
            }.toIndexedSeq
        )
      }
    case r: Refinement =>
      newGenericSurfaceOf(r.info)
    case t if isScalaEnum(t) =>
      enumSurfaceOf(t, Nil)
    case t if hasStringUnapply(t) && !isOutOfReach(t) =>
      // Build EnumSurface.apply code
      // EnumSurface(classOf[t], { (cl: Class[?], s: String) => (companion object).unapply(s).asInstanceOf[Option[Any]] }
      val unapplyMethod = getStringUnapply(t).get
      val m             = requiredCompanionOf(t).select(unapplyMethod)
      val newFn         = Lambda(
        owner = Symbol.spliceOwner,
        tpe =
          MethodType(List("cl", "s"))(
            _ => List(TypeRepr.of[Class[?]], TypeRepr.of[String]),
            _ => TypeRepr.of[Option[Any]]
          ),
        rhsFn =
          (sym: Symbol, paramRefs: List[Tree]) =>
            val strVarRef = paramRefs(1).asExprOf[String].asTerm
            val expr      = Select
              .unique(Apply(m, List(strVarRef)), "asInstanceOf")
              .appliedToType(TypeRepr.of[Option[Any]])
            expr.changeOwner(sym)
      )
      '{
        EnumSurface(
          ${
            clsOf(t)
          },
          ${
            newFn.asExprOf[(Class[?], String) => Option[Any]]
          }
        )
      }
    case t if collectSubtypes && t.typeSymbol.flags.is(Flags.Sealed) =>
      // Case objects are left out: they have no fields to describe
      val subtypes = t
        .typeSymbol
        .children
        .filter(c => c.isClassDef && !c.flags.is(Flags.Module) && !isGeneric(c) && isPublic(c))
        .map(c => surfaceOf(c.typeRef))
      '{
        new SealedSurface(
          ${
            clsOf(t)
          },
          ${
            Expr.ofSeq(subtypes)
          }.toIndexedSeq
        )
      }
    case t =>
      newGenericSurfaceOf(t)
  }

  private def isGeneric(s: Symbol): Boolean = s
    .primaryConstructor
    .paramSymss
    .flatten
    .exists(_.isTypeParam)

  // The generated code must be able to refer to the class from any package. A class nested in another
  // class or a trait needs an instance of it, so only objects and packages may enclose it
  private def isPublic(s: Symbol): Boolean =
    s.isClassDef && !s.flags.is(Flags.Private) && !s.flags.is(Flags.Protected) &&
      s.privateWithin.isEmpty && {
        val owner = s.owner
        owner.isNoSymbol || owner.flags.is(Flags.Package) ||
        (owner.flags.is(Flags.Module) && isPublic(owner))
      }

  /**
    * Whether the generated code can refer to an enum `t`, or to one of its cases. An enum nested in
    * an instance needs a path to it
    */
  private def isReachable(t: TypeRepr, s: Symbol): Boolean =
    isPublic(s) || (
      isNestedInInstance(t.typeSymbol) && !isOutOfReach(t) &&
        // Inside the instance: the enum, the companion that holds the case, and the case
        ownersOf(s)
          .takeWhile(o => o.flags.is(Flags.Module) || o == s)
          .forall(o =>
            !o.flags.is(Flags.Private) && !o.flags.is(Flags.Protected) && o.privateWithin.isEmpty
          )
    )

  private def hasOptionReturnType(d: DefDef, retElementType: TypeRepr): Boolean =
    if d.returnTpt.tpe <:< TypeRepr.of[Option[?]] then
      val typeArgs = typeArgsOf(d.returnTpt.tpe)
      typeArgs.headOption match
        case Some(t) if t =:= retElementType =>
          true
        // Seen from outside the instance, `outer.Inner` differs from the declared `this.Inner`
        case Some(t: TypeRef) =>
          isNestedInInstance(t.typeSymbol) && t.typeSymbol == retElementType.typeSymbol
        case _ =>
          false
    else
      false

  private def hasStringUnapply(t: TypeRepr): Boolean = getStringUnapply(t).isDefined

  private def getStringUnapply(t: TypeRepr): Option[Symbol] =
    t.typeSymbol.companionClass match
      case cp: Symbol =>
        val methodOpt = cp.methodMember("unapply").headOption
        methodOpt.map(_.tree) match
          case Some(m: DefDef) if m.paramss.size == 1 && hasOptionReturnType(m, t) =>
            val args: List[ParamClause] = m.paramss
            args.headOption.flatMap(_.params.headOption) match
              // Is the first argument type String? def unapply(s: String)
              case Some(v: ValDef) if v.tpt.tpe =:= TypeRepr.of[String] =>
                methodOpt
              case _ =>
                None
          case _ =>
            None
      case null =>
        None

  private case class MethodArg(
      name: String,
      tpe: TypeRepr,
      defaultValueGetter: Option[Symbol],
      defaultMethodArgGetter: Option[Symbol],
      isImplicit: Boolean,
      isRequired: Boolean,
      isSecret: Boolean,
      annotations: Expr[Seq[Annotation]]
  )

  private def resolveType(t: TypeRepr, typeArgTable: Map[String, TypeRepr]): TypeRepr =
    t match
      case a: AppliedType =>
        // println(s"===  a.args ${a.args}")
        // println(s"===  typeArgTable ${typeArgTable}")
        val resolvedTypeArgs = a
          .args
          .map {
            case p if p.typeSymbol.isTypeParam && typeArgTable.contains(p.typeSymbol.name) =>
              typeArgTable(p.typeSymbol.name)
            case other =>
              resolveType(other, typeArgTable)
          }
        // println(s"===  resolvedTypeArgs ${resolvedTypeArgs}")
        // Need to use the base type of the applied type to replace the type parameters
        a.tycon.appliedTo(resolvedTypeArgs)
      case TypeRef(_, name) if typeArgTable.contains(name) =>
        typeArgTable(name)
      case other =>
        other

  private def methodArgsOf(t: TypeRepr, method: Symbol): List[List[MethodArg]] =
    // println(s"==== method args of ${fullTypeNameOf(t)}")

    val defaultValueMethods = t
      .typeSymbol
      .companionClass
      .declaredMethods
      .filter { m =>
        m.name.startsWith("apply$default$") || m.name.startsWith("$lessinit$greater$default$")
      }

    val typeArgTable = typeMappingTable(t, method)

    val paramss: List[List[Symbol]] = method
      .paramSymss
      .filter { lst =>
        // Empty arg is allowed
        lst.isEmpty ||
        // Remove type params or implicit ClassTag evidences as MethodSurface can't pass type parameters
        !lst.forall { x =>
          def hasFlag(flag: Flags) = x.flags.is(flag)
          def isClassTag           = x.typeRef <:< TypeRepr.of[ClassTag[?]]
          // Since Scala 3.6 context bounds are mapped to using parameters
          // In Scala 3.5 and earlier context bounds are mapped to implicit arguments
          x.isTypeParam || ((hasFlag(Flags.Implicit) || hasFlag(Flags.Given)) && isClassTag)
        }
      }

    paramss.map { params =>
      params
        .zipWithIndex
        .map((x, i) => (x, i + 1, t.memberType(x)))
        .collect { case (s: Symbol, i: Int, v: TypeRepr) =>
          // E.g. case class Foo(a: String)(implicit b: Int)
          // println(s"=== ${v.show} ${s.flags.show} ${s.flags.is(Flags.Implicit)}")
          // Substitute type param to actual types

          val resolved = resolveType(seenFromOuterOf(t, v), typeArgTable)

          val isSecret           = hasSecretAnnotation(s) || isSecretMember(t, method, s.name)
          val isRequired         = hasRequiredAnnotation(s)
          val isImplicit         = s.flags.is(Flags.Implicit)
          val annotations        = extractAnnotations(s)
          val defaultValueGetter = defaultValueMethods.find(m => m.name.endsWith(s"$$${i}"))

          val defaultMethodArgGetter =
            val targetMethodName = method.name + "$default$" + i
            t.typeSymbol
              .declaredMethods
              .find { m =>
                // println(s"=== target: ${m.name}, ${m.owner.name}")
                m.name == targetMethodName
              }
          MethodArg(
            s.name,
            resolved,
            defaultValueGetter,
            defaultMethodArgGetter,
            isImplicit,
            isRequired,
            isSecret,
            annotations
          )
        }
    }

  end methodArgsOf

  private def hasSecretAnnotation(s: Symbol): Boolean =
    val t = TypeRepr.of[wvlet.uni.surface.secret]
    s.hasAnnotation(t.typeSymbol)

  // A case class field can implement a @secret member of a parent, such as a sealed trait
  private def isSecretMember(t: TypeRepr, method: Symbol, name: String): Boolean =
    method.isClassConstructor &&
      t.baseClasses
        .exists { c =>
          (c.declaredField(name) :: c.declaredMethod(name)).exists(m =>
            !m.isNoSymbol && hasSecretAnnotation(m)
          )
        }

  private def hasRequiredAnnotation(s: Symbol): Boolean =
    val t = TypeRepr.of[wvlet.uni.surface.required]
    s.hasAnnotation(t.typeSymbol)

  // The compiler's own annotations, e.g., @SourceFile, which holds the source path, and @Child
  private def isCompilerInternal(annot: Term): Boolean = annot
    .tpe
    .typeSymbol
    .fullName
    .startsWith("scala.annotation.internal.")

  /**
    * Extract annotations on a class, leaving out the compiler's own
    */
  private def classAnnotationsOf(s: Symbol): Expr[Seq[Annotation]] = extractAnnotations(
    s,
    includeInternal = false
  )

  /**
    * Extract all annotations from a symbol with their primitive parameter values
    */
  private def extractAnnotations(
      s: Symbol,
      includeInternal: Boolean = true
  ): Expr[Seq[Annotation]] =
    val annotationExprs = s
      .annotations
      .filter(a => includeInternal || !isCompilerInternal(a))
      .flatMap { annot =>
        annot match
          case Apply(Select(New(tpt), _), args) =>
            val annotType     = tpt.tpe
            val annotName     = annotType.typeSymbol.name
            val annotFullName = annotType
              .typeSymbol
              .fullName
              .stripSuffix("$")
              .replaceAll("\\$+", ".")

            // Extract annotation constructor parameter names
            val paramNames: List[String] = annotType
              .typeSymbol
              .primaryConstructor
              .paramSymss
              .flatten
              .filterNot(_.isTypeParam)
              .map(_.name)

            // Extract parameter values as expressions, handling both positional and named args
            val paramExprs: List[Expr[(String, Any)]] = args
              .zipWithIndex
              .flatMap { case (arg, idx) =>
                arg match
                  case NamedArg(argName, argValue) =>
                    // Named argument: use the provided name
                    extractPrimitiveValue(argValue).map { valueExpr =>
                      '{
                        (
                          ${
                            Expr(argName)
                          },
                          ${
                            valueExpr
                          }
                        )
                      }
                    }
                  case _ =>
                    // Positional argument: use the parameter name at this position
                    val paramName = paramNames.lift(idx).getOrElse(s"arg${idx}")
                    extractPrimitiveValue(arg).map { valueExpr =>
                      '{
                        (
                          ${
                            Expr(paramName)
                          },
                          ${
                            valueExpr
                          }
                        )
                      }
                    }
              }

            val paramsMapExpr: Expr[Map[String, Any]] =
              if paramExprs.isEmpty then
                '{
                  Map.empty[String, Any]
                }
              else
                '{
                  Map(
                    ${
                      Varargs(paramExprs)
                    }*
                  )
                }

            Some(
              '{
                Annotation(
                  ${
                    Expr(annotName)
                  },
                  ${
                    Expr(annotFullName)
                  },
                  ${
                    paramsMapExpr
                  }
                )
              }
            )

          case _ =>
            None
      }
    if annotationExprs.isEmpty then
      '{
        Seq.empty
      }
    else
      Expr.ofSeq(annotationExprs)

  end extractAnnotations

  /**
    * Extract a primitive value from an annotation argument tree
    */
  private def extractPrimitiveValue(tree: Tree): Option[Expr[Any]] =
    tree match
      case Literal(StringConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(IntConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(LongConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(FloatConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(DoubleConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(BooleanConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(ByteConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(ShortConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(CharConstant(v)) =>
        Some(Expr(v).asExprOf[Any])
      case Literal(ClassOfConstant(tpe)) =>
        Some(Literal(ClassOfConstant(tpe)).asExprOf[Any])
      // A long string split as "..." + "...", as scalafmt formats it
      case Apply(Select(_, "+"), List(_)) =>
        constantString(tree).map(v => Expr(v).asExprOf[Any])
      // Handle Typed wrapper (e.g., Typed(Repeated(...), ...))
      case Typed(expr, _) =>
        extractPrimitiveValue(expr)
      // Handle arrays/varargs (Repeated)
      case Repeated(elems, _) =>
        val elemExprs = elems.flatMap(e => extractPrimitiveValue(e))
        if elemExprs.size == elems.size then
          Some(
            '{
              Seq(
                ${
                  Varargs(elemExprs)
                }*
              )
            }.asExprOf[Any]
          )
        else
          None
      // Handle Select for enum values or constants
      case Select(_, _) =>
        // Try to evaluate as a constant
        tree.asExpr match
          case '{
                $v: t
              } =>
            tree match
              case term: Term =>
                term.tpe.widenTermRefByName match
                  case ConstantType(c) =>
                    extractPrimitiveValue(Literal(c))
                  case _ =>
                    // For enum values, we can try to capture them
                    Some(term.asExpr.asExprOf[Any])
              case _ =>
                None
      case Ident(_) =>
        // Try to resolve as a constant reference
        tree match
          case term: Term =>
            term.tpe.widenTermRefByName match
              case ConstantType(c) =>
                extractPrimitiveValue(Literal(c))
              case _ if term.symbol.flags.is(Flags.Enum) =>
                // An imported enum case (e.g., `GET` after `import HttpMethod.*`). Refer to it by
                // its symbol so the splice does not depend on the imports at the use site
                Some(Ref(term.symbol).asExprOf[Any])
              case _ =>
                None
          case _ =>
            None
      case _ =>
        None

  // The value of a string literal or a concatenation of string literals
  private def constantString(tree: Tree): Option[String] =
    tree match
      case Literal(StringConstant(v)) =>
        Some(v)
      case Inlined(_, Nil, expr) =>
        constantString(expr)
      case Typed(expr, _) =>
        constantString(expr)
      case Apply(Select(lhs, "+"), List(rhs)) =>
        for
          l <- constantString(lhs)
          r <- constantString(rhs)
        yield l + r
      // A reference to a constant, such as a `final val` String
      case term: Term =>
        term.tpe.widenTermRefByName match
          case ConstantType(StringConstant(v)) =>
            Some(v)
          case _ =>
            None
      case _ =>
        None

  private def constructorParametersOf(t: TypeRepr): Expr[Seq[MethodParameter]] = methodParametersOf(
    t,
    t.typeSymbol.primaryConstructor
  )

  private def methodParametersOf(t: TypeRepr, method: Symbol): Expr[Seq[MethodParameter]] =
    val methodName = method.name
    val methodArgs = methodArgsOf(t, method).flatten
    val argClasses = methodArgs.map { arg =>
      clsOf(arg.tpe.dealias)
    }
    val isConstructor                   = t.typeSymbol.primaryConstructor == method
    val constructorRef: Expr[MethodRef] =
      '{
        MethodRef(
          owner =
            ${
              clsOf(t)
            },
          name =
            ${
              Expr(methodName)
            },
          paramTypes =
            ${
              Expr.ofSeq(argClasses)
            },
          isConstructor =
            ${
              Expr(isConstructor)
            }
        )
      }

    // println(s"======= ${t.typeSymbol.memberMethods}")

    val paramExprs =
      for (field, i) <- methodArgs.zipWithIndex
      yield
        val paramType = field.tpe
        val paramName = field.name

        // Related example:
        // https://github.com/lampepfl/dotty-macro-examples/blob/aed51833db652f67741089721765ad5a349f7383/defaultParamsInference/src/macro.scala
        val defaultValue: Expr[Option[() => Any]] =
          field.defaultValueGetter.flatMap(m => companionOf(t).map(m -> _)) match
            case Some((m, companion)) =>
              // Populate method type parameters with Any type
              val dummyTypeList: List[TypeRepr] =
                m.paramSymss
                  .flatten
                  .map { tp =>
                    TypeRepr.of[Any]
                  }
                  .toList
              val dv: Term = companion.select(m).appliedToTypes(dummyTypeList)
              '{
                Some(() =>
                  ${
                    dv.asExprOf[Any]
                  }
                )
              }
            case _ =>
              '{
                None
              }

        // Generate a field accessor { (x:Any) => x.asInstanceOf[A].(field name) }
        val paramIsAccessible =
          t.typeSymbol.fieldMember(paramName) match
            case nt if nt == Symbol.noSymbol =>
              false
            case m if m.flags.is(Flags.Private) =>
              false
            case m if m.flags.is(Flags.Protected) =>
              false
            case m if m.flags.is(Flags.Artifact) =>
              false
            case m if m.privateWithin.nonEmpty =>
              false
            case _ =>
              true
        // println(s"${paramName} ${paramIsAccessible}")

        val accessor: Expr[Option[Any => Any]] =
          if method.isClassConstructor && paramIsAccessible then
            // MethodParameter.accessor[(owner type), (parameter type]]
            val accessorMethod: Symbol =
              TypeRepr.of[MethodParameter.type].typeSymbol.methodMember("accessor").head
            val objRef = Ref(TypeRepr.of[MethodParameter].typeSymbol.companionModule)

            def resolveType(tpe: TypeRepr): TypeRepr =
              tpe match
                case b: TypeBounds =>
                  TypeRepr.of[Any]
                case _ =>
                  tpe

            val t1 = resolveType(t)
            val t2 = resolveType(paramType)

            val typedAccessor = objRef.select(accessorMethod).appliedToTypes(List(t1, t2))
            val methodCall    = typedAccessor.appliedToArgs(List(Literal(ClassOfConstant(t1))))

            val lambda = Lambda(
              owner = Symbol.spliceOwner,
              tpe = MethodType(List("x"))(_ => List(t1), _ => t2),
              rhsFn =
                (sym, params) =>
                  val x    = params.head.asInstanceOf[Term]
                  val expr = Select.unique(x, paramName)
                  expr.changeOwner(sym)
            )
            val accMethod = methodCall.appliedToArgs(List(lambda))
            // println(s"=== ${accMethod.show}")

            // Generate code like :
            // {{{
            //   MethodParameter.accessor[t1, t2](classOf[t1]){(x:t1) => x.(field name) }
            // }}}
            '{
              Some(
                ${
                  accMethod.asExprOf[Any => Any]
                }
              )
            }
          else
            '{
              None
            }

        val methodArgAccessor: Expr[Option[Any => Any]] =
          field.defaultMethodArgGetter match
            case None =>
              '{
                None
              }
            case Some(m) =>
              val lambda = Lambda(
                owner = Symbol.spliceOwner,
                tpe = MethodType(List("x"))(_ => List(TypeRepr.of[Any]), _ => TypeRepr.of[Any]),
                rhsFn =
                  (sym, params) =>
                    val x    = params.head.asInstanceOf[Term]
                    val expr = clsCast(x, t).select(m)
                    expr.changeOwner(sym)
              )
              '{
                Some(
                  ${
                    lambda.asExprOf[Any => Any]
                  }
                )
              }

        // Using StaticMethodParameter when supportin Scala.js in Scala 3.
        // TODO: Deprecate RuntimeMethodParameter
        '{
          StaticMethodParameter(
            method =
              ${
                constructorRef
              },
            index =
              ${
                Expr(i)
              },
            name =
              ${
                Expr(paramName)
              },
            isRequired =
              ${
                Expr(field.isRequired)
              },
            isSecret =
              ${
                Expr(field.isSecret)
              },
            surface =
              ${
                surfaceOf(paramType)
              },
            defaultValue =
              ${
                defaultValue
              },
            accessor =
              ${
                accessor
              },
            methodArgAccessor =
              ${
                methodArgAccessor
              },
            annotations =
              ${
                field.annotations
              }
          )
        }
    Expr.ofSeq(paramExprs)

  end methodParametersOf

  private def getTree(e: Expr[?]): Tree =
    val f = e.getClass().getDeclaredField("tree")
    f.setAccessible(true)
    val tree = f.get(e)
    tree.asInstanceOf[Tree]

  def methodsOf(t: Type[?]): Expr[Seq[MethodSurface]] = methodsOf(TypeRepr.of(using t))

  // To reduce the byte code size, we need to memoize the generated surface bound to a variable
  private var surfaceToVar = ListMap.empty[TypeRepr, Symbol]

  // Set in methodsOf only: it binds each surface to a variable, whereas surfaceOf repeats the code of
  // a type at every use, so the subtypes of a large hierarchy could exceed the method size limit
  private var collectSubtypes = false

  private def methodsOf(t: TypeRepr): Expr[Seq[MethodSurface]] =
    collectSubtypes = true
    // Run just for collecting known surfaces. seen variable will be updated
    methodsOfInternal(t)

    // Create a var def table for replacing surfaceOf[xxx] to __s0, __s1, ...
    var surfaceVarCount = 0
    seen
      // Exclude primitive type surface
      .toSeq
      // Exclude primitive surfaces as it is already defined in Primitive object
      .filterNot(x => primitiveTypeFactory.isDefinedAt(x._1))
      .map { (tpe, order) =>
        // first list all lazy vals, otherwise there is a risk of forward reference error across strict vals
        (tpe, (!lazySurface.contains(tpe), order))
      }
      .sortBy(_._2)
      .reverse
      .foreach { (tpe, order) =>
        // Update the cache so that the next call of surfaceOf method will use the local varaible reference
        surfaceToVar += tpe ->
          Symbol.newVal(
            Symbol.spliceOwner,
            // Use alphabetically ordered variable names
            f"__s${surfaceVarCount}%03X",
            TypeRepr.of[Surface],
            if lazySurface.contains(tpe) then
              // If the surface itself is lazy, we need to eagerly initialize it to update the surface cache
              Flags.EmptyFlags
            else
              // Use lazy val to avoid forward reference error
              Flags.Lazy
            ,
            Symbol.noSymbol
          )
        surfaceVarCount += 1
      }

    // Clear surface cache
    memo.clear()
    seen = ListMap.empty
    seenMethodParent.clear()

    val surfaceDefs: List[ValDef] =
      surfaceToVar
        .toSeq
        .map { case (tpe, sym) =>
          ValDef(sym, Some(surfaceOf(tpe, useVarRef = false).asTerm.changeOwner(sym)))
        }
        .toList

    /**
      * Generate a code like this:
      *
      * {{ lazy val __s000 = Surface.of[A]; lazy val __s001 = Surface.of[B] ...
      *
      * ClassMethodSurface( .... ) }}
      */
    val expr = Block(surfaceDefs, methodsOfInternal(t).asTerm).asExprOf[Seq[MethodSurface]]

    // println(s"===  methodOf: ${t.typeSymbol.fullName} => \n${expr.show}")
    expr

  end methodsOf

  private val seenMethodParent = scala.collection.mutable.Set[TypeRepr]()

  private def methodsOfInternal(targetType: TypeRepr): Expr[Seq[MethodSurface]] =
    if seenMethodParent.contains(targetType) then
      sys.error(s"recursive method found in: ${targetType.typeSymbol.fullName}")
    else
      seenMethodParent += targetType
      val localMethods   = localMethodsOf(targetType).distinct.sortBy(_.name)
      val methodSurfaces = localMethods
        .map(m => (m, m.tree))
        .collect { case (m, df: DefDef) =>
          val mod          = Expr(modifierBitMaskOf(m))
          val owner        = surfaceOf(targetType)
          val name         = Expr(m.name)
          val typeArgTable = typeMappingTable(targetType, m)
          val returnType   = resolveType(df.returnTpt.tpe, typeArgTable)
          // println(s"======= ${returnType.show}")
          val ret = surfaceOf(returnType)
          // println(s"==== method of: def ${m.name}")
          val params            = methodParametersOf(targetType, m)
          val args              = methodArgsOf(targetType, m)
          val methodCaller      = createMethodCaller(targetType, m, args)
          val methodAnnotations = extractAnnotations(m)
          val declaringType     = Expr(Some(m.owner.fullName))
          '{
            ClassMethodSurface(
              ${
                mod
              },
              ${
                owner
              },
              ${
                name
              },
              ${
                ret
              },
              ${
                params
              }.toIndexedSeq,
              ${
                methodCaller
              },
              ${
                methodAnnotations
              },
              ${
                declaringType
              }
            )
          }
        }
      val expr = Expr.ofSeq(methodSurfaces)
      expr

  private def isTypeParam(t: TypeRepr): Boolean =
    t match
      case TypeRef(prefix, typeName) if prefix.toString == "NoPrefix" =>
        true
      case _ =>
        false

  private def clsCast(term: Term, t: TypeRepr): Term = Select
    .unique(term, "asInstanceOf")
    .appliedToType(t)

  private def createMethodCaller(
      objectType: TypeRepr,
      m: Symbol,
      methodArgss: List[List[MethodArg]]
  ): Expr[Option[(Any, Seq[Any]) => Any]] =
    // Build { (x: Any, args: Seq[Any]) => x.asInstanceOf[t].<method>(.. args) }
    val methodTypeParams: List[TypeParamClause] =
      m.tree match
        case df: DefDef =>
          df.paramss
            .collect { case t: TypeParamClause =>
              t
            }
        case _ =>
          List.empty

    val lambda = Lambda(
      owner = Symbol.spliceOwner,
      tpe =
        MethodType(List("x", "args"))(
          _ => List(TypeRepr.of[Any], TypeRepr.of[Seq[Any]]),
          _ => TypeRepr.of[Any]
        ),
      rhsFn =
        (sym, params) =>
          val x    = params(0).asInstanceOf[Term]
          val args = params(1).asInstanceOf[Term]
          val expr = clsCast(x, objectType).select(m)

          var index                     = 0
          val argList: List[List[Term]] = methodArgss.map { lst =>
            lst.collect {
              // If the arg is implicit, no need to explicitly bind it
              case arg if !arg.isImplicit =>
                val extracted = Select.unique(args, "apply").appliedTo(Literal(IntConstant(index)))
                index += 1
                clsCast(extracted, arg.tpe)
            }
          }
          if argList.isEmpty then
            val newExpr =
              m.tree match
                case d: DefDef if d.trailingParamss.nonEmpty =>
                  // An empty arg method, e.g., def methodName()
                  expr.appliedToNone
                case _ =>
                  // No arg method, e.g., def methodName: Unit
                  expr
            newExpr.changeOwner(sym)
          else
            // Bind to function arguments
            val newExpr =
              if methodTypeParams.isEmpty then
                expr.appliedToArgss(argList)
              else
                // For generic functions, type params also need to be applied
                val dummyTypeParams = methodTypeParams.map(x => TypeRepr.of[Any])
                // println(s"---> ${m.name} type param count: ${methodTypeParams.size}, arg size: ${argList.size}")
                expr.appliedToTypes(dummyTypeParams).appliedToArgss(argList)
            newExpr.changeOwner(sym)
    )
    '{
      Some(
        ${
          lambda.asExprOf[(Any, Seq[Any]) => Any]
        }
      )
    }

  end createMethodCaller

  private def localMethodsOf(t: TypeRepr): Seq[Symbol] =
    def allMethods = t
      .typeSymbol
      .methodMembers
      .filter { x =>
        nonObject(x.owner) && x.isDefDef &&
        // x.isPublic &&
        x.privateWithin.isEmpty && !x.flags.is(Flags.Private) && !x.flags.is(Flags.Protected) &&
        !x.flags.is(Flags.PrivateLocal) && !x.isClassConstructor && !x.flags.is(Flags.Artifact) &&
        !x.flags.is(Flags.Synthetic) && !x.flags.is(Flags.Macro) && !x.flags.is(Flags.Implicit) &&
        !x.flags.is(Flags.FieldAccessor) &&
        // Exclude methods from Java
        !x.flags.is(Flags.JavaDefined)
      }
      .filter { x =>
        val name = x.name
        // Default-argument getters (f$default$1) neither start with $ nor carry the
        // Synthetic flag, so they need their own exclusion
        !name.startsWith("$") && name != "<init>" && !name.contains("$default$")
      }

    allMethods.filter(m => isOwnedByTargetClass(m, t))

  private def nonObject(x: Symbol): Boolean =
    !x.flags.is(Flags.Synthetic) && !x.flags.is(Flags.Artifact) && x.fullName != "scala.Any" &&
      x.fullName != "java.lang.Object" &&
      // Exclude caes class methods
      x.fullName != "scala.Product"

  private def isOwnedByTargetClass(m: Symbol, t: TypeRepr): Boolean =
    m.owner == t.typeSymbol || t.baseClasses.filter(nonObject).exists(_ == m.owner)

  private def modifierBitMaskOf(m: Symbol): Int =
    var mod = 0

    if !m.flags.is(Flags.Private) && !m.flags.is(Flags.Protected) && !m.flags.is(Flags.PrivateLocal)
    then
      mod |= MethodModifier.PUBLIC
    if m.flags.is(Flags.Private) then
      mod |= MethodModifier.PRIVATE
    if m.flags.is(Flags.Protected) then
      mod |= MethodModifier.PROTECTED
    if m.flags.is(Flags.JavaStatic) then
      mod |= MethodModifier.STATIC
    if m.flags.is(Flags.Final) then
      mod |= MethodModifier.FINAL
    if m.flags.is(Flags.Abstract) then
      mod |= MethodModifier.ABSTRACT
    mod

  def surfaceFromClass(cl: Class[?]): Expr[Surface] =
    val name               = cl.getName
    val rawType            = Class.forName(name)
    val constructors       = rawType.getConstructors
    val (typeArgs, params) =
      if constructors.nonEmpty then
        val primaryConstructor                = constructors(0)
        val paramSurfaces: Seq[Expr[Surface]] =
          primaryConstructor
            .getParameterTypes
            .map { paramType =>
              val tastyType = quotes.reflect.TypeRepr.typeConstructorOf(paramType)
              surfaceOf(tastyType)
            }
            .toSeq
        // FIXME: Use TastyInspector as runtime-like reflection for Scala 3
        val params: Seq[Expr[Parameter]] = Seq.empty
        (Expr.ofSeq(paramSurfaces), Expr.ofSeq(params))
      else
        (
          '{
            Seq.empty[Surface]
          },
          '{
            Seq.empty[Parameter]
          }
        )

    '{
      new GenericSurface(
        rawType = Class.forName(
          ${
            Expr(name)
          }
        ),
        typeArgs =
          ${
            typeArgs
          }
      )
    }

  end surfaceFromClass

end CompileTimeSurfaceFactory
