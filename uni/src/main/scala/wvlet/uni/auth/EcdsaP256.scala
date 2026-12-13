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
package wvlet.uni.auth

import wvlet.uni.util.Sha256

import java.math.BigInteger

/**
  * ECDSA verification on NIST P-256 with SHA-256 (JWS `ES256`) in pure Scala, since Scala Native
  * has no `java.security`. Verification uses only public values, so it needs no constant-time
  * arithmetic.
  */
private[uni] object EcdsaP256:
  private def hex(s: String): BigInteger = BigInteger(s, 16)

  val p: BigInteger  = hex("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff")
  val b: BigInteger  = hex("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b")
  val n: BigInteger  = hex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")
  val gx: BigInteger = hex("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296")
  val gy: BigInteger = hex("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")

  private val Three = BigInteger.valueOf(3)

  /** Whether (x, y) is a point on the curve, with both coordinates in [0, p) */
  def isOnCurve(x: BigInteger, y: BigInteger): Boolean =
    x.signum() >= 0 && x.compareTo(p) < 0 && y.signum() >= 0 && y.compareTo(p) < 0 && {
      // y^2 = x^3 - 3x + b
      val lhs = y.multiply(y).mod(p)
      val rhs = x.multiply(x).multiply(x).subtract(x.multiply(Three)).add(b).mod(p)
      lhs == rhs
    }

  /**
    * Verifies a JWS ES256 signature: `signature` is `r || s`, 32 bytes each (RFC 7518 3.4), not
    * DER. The caller has checked that (x, y) is on the curve.
    */
  def verify(x: BigInteger, y: BigInteger, message: Array[Byte], signature: Array[Byte]): Boolean =
    if signature.length != 64 then
      false
    else
      val r = BigInteger(1, java.util.Arrays.copyOfRange(signature, 0, 32))
      val s = BigInteger(1, java.util.Arrays.copyOfRange(signature, 32, 64))
      if !inRange(r) || !inRange(s) then
        false
      else
        // P-256 and SHA-256 have the same size, so the hash needs no truncation
        val e  = BigInteger(1, Sha256.digest(message))
        val w  = s.modInverse(n)
        val u1 = e.multiply(w).mod(n)
        val u2 = r.multiply(w).mod(n)
        val g  = Point(gx, gy, BigInteger.ONE)
        val q  = Point(x, y, BigInteger.ONE)
        val pt = twoScalarMultiply(u1, g, u2, q)
        !pt.isInfinity && pt.affineX.mod(n) == r

  private def inRange(v: BigInteger): Boolean = v.signum() > 0 && v.compareTo(n) < 0

  /** A point in Jacobian coordinates: (X / Z^2, Y / Z^3); Z = 0 is the point at infinity */
  private case class Point(x: BigInteger, y: BigInteger, z: BigInteger):
    def isInfinity: Boolean = z.signum() == 0
    def affineX: BigInteger =
      val zInv = z.modInverse(p)
      x.multiply(zInv).multiply(zInv).mod(p)

  private val Infinity = Point(BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

  // dbl-2001-b for a = -3
  private def double(pt: Point): Point =
    if pt.isInfinity || pt.y.signum() == 0 then
      Infinity
    else
      val delta = pt.z.multiply(pt.z).mod(p)
      val gamma = pt.y.multiply(pt.y).mod(p)
      val beta  = pt.x.multiply(gamma).mod(p)
      val alpha = Three.multiply(pt.x.subtract(delta)).multiply(pt.x.add(delta)).mod(p)
      val x3    = alpha.multiply(alpha).subtract(beta.shiftLeft(3)).mod(p)
      val yz    = pt.y.add(pt.z)
      val z3    = yz.multiply(yz).subtract(gamma).subtract(delta).mod(p)
      val y3    = alpha
        .multiply(beta.shiftLeft(2).subtract(x3))
        .subtract(gamma.multiply(gamma).shiftLeft(3))
        .mod(p)
      Point(x3, y3, z3)

  // add-2007-bl
  private def add(a: Point, c: Point): Point =
    if a.isInfinity then
      c
    else if c.isInfinity then
      a
    else
      val z1z1 = a.z.multiply(a.z).mod(p)
      val z2z2 = c.z.multiply(c.z).mod(p)
      val u1   = a.x.multiply(z2z2).mod(p)
      val u2   = c.x.multiply(z1z1).mod(p)
      val s1   = a.y.multiply(c.z).multiply(z2z2).mod(p)
      val s2   = c.y.multiply(a.z).multiply(z1z1).mod(p)
      val h    = u2.subtract(u1).mod(p)
      val r    = s2.subtract(s1).shiftLeft(1).mod(p)
      if h.signum() == 0 then
        if r.signum() == 0 then
          double(a)
        else
          Infinity
      else
        val i  = h.shiftLeft(1).pow(2).mod(p)
        val j  = h.multiply(i).mod(p)
        val v  = u1.multiply(i).mod(p)
        val x3 = r.multiply(r).subtract(j).subtract(v.shiftLeft(1)).mod(p)
        val y3 = r.multiply(v.subtract(x3)).subtract(s1.multiply(j).shiftLeft(1)).mod(p)
        val zs = a.z.add(c.z)
        val z3 = zs.multiply(zs).subtract(z1z1).subtract(z2z2).multiply(h).mod(p)
        Point(x3, y3, z3)

  /** u1 * g + u2 * q in one pass over the bits (Shamir's trick) */
  private def twoScalarMultiply(u1: BigInteger, g: Point, u2: BigInteger, q: Point): Point =
    val gq  = add(g, q)
    var acc = Infinity
    var bit = math.max(u1.bitLength(), u2.bitLength()) - 1
    while bit >= 0 do
      acc = double(acc)
      val b1 = u1.testBit(bit)
      val b2 = u2.testBit(bit)
      if b1 && b2 then
        acc = add(acc, gq)
      else if b1 then
        acc = add(acc, g)
      else if b2 then
        acc = add(acc, q)
      bit -= 1
    acc

end EcdsaP256
