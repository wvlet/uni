/* Names the fuzzing.md snippets use without defining them. */
package snippets.unitest.fuzzing

import wvlet.uni.test.check.Gen

// Expr and its generator come from property.md
enum Expr:
  case Num(v: Int)
  case Neg(e: Expr)
  case Add(args: List[Expr])

val expr: Gen[Expr] =
  Gen.recursive(Gen.chooseNum(0, 9).map(Expr.Num(_))) { child =>
    Gen.oneOfGen(child.map(Expr.Neg(_)), Gen.listOf(child).map(Expr.Add(_)))
  }
