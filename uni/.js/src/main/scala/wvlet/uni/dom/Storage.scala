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
package wvlet.uni.dom

import org.scalajs.dom
import wvlet.uni.util.settings.LocalStorageBackend
import wvlet.uni.rx.RxVar

import scala.compiletime.{constValueTuple, summonAll}
import scala.deriving.Mirror

/**
  * Type class for serializing/deserializing storage values.
  *
  * A Scala 3 enum whose cases take no parameters can derive one, storing each value by its case
  * name:
  * {{{
  * enum Theme derives StorageCodec:
  *   case Light, Dark
  * }}}
  */
trait StorageCodec[A]:
  def encode(value: A): String
  def decode(raw: String): Option[A]

object StorageCodec:
  given stringCodec: StorageCodec[String] with
    def encode(value: String): String       = value
    def decode(raw: String): Option[String] = Some(raw)

  given intCodec: StorageCodec[Int] with
    def encode(value: Int): String       = value.toString
    def decode(raw: String): Option[Int] = raw.toIntOption

  given longCodec: StorageCodec[Long] with
    def encode(value: Long): String       = value.toString
    def decode(raw: String): Option[Long] = raw.toLongOption

  given doubleCodec: StorageCodec[Double] with
    def encode(value: Double): String       = value.toString
    def decode(raw: String): Option[Double] = raw.toDoubleOption

  given booleanCodec: StorageCodec[Boolean] with
    def encode(value: Boolean): String       = value.toString
    def decode(raw: String): Option[Boolean] = raw.toBooleanOption

  /**
    * Derive a codec for an enum (`enum E derives StorageCodec`) that stores a value by its case
    * name. Decoding an unknown name, e.g. after a case was renamed, returns `None`, so a
    * [[StorageVar]] falls back to its default. Enums with parameterized cases are rejected at
    * compile time.
    */
  inline def derived[A](using m: Mirror.SumOf[A]): StorageCodec[A] =
    // One summon for all cases rather than an inline call per case, which would hit the
    // compiler's inline depth limit (32) on large enums
    val values = summonAll[Tuple.Map[m.MirroredElemTypes, ValueOf]].toList
    val labels = constValueTuple[m.MirroredElemLabels].toList
    enumCodec[A](labels, values)

  // Not inline: the derived codec of each enum shares this code. It also keeps the inlined body to
  // plain values: scalac 3.9.0 crashes (erasure: "no owner from labels.zip") on a `derives` in the
  // same compilation run, such as ColorScheme's, when the body itself zips and maps these lists
  private def enumCodec[A](labels: List[Any], values: List[Any]): StorageCodec[A] =
    val cases = labels
      .zip(values)
      .map { (l, v) =>
        l.asInstanceOf[String] -> v.asInstanceOf[ValueOf[A]].value
      }
    val byName  = cases.toMap
    val byValue = cases.map(_.swap).toMap
    new StorageCodec[A]:
      def encode(value: A): String       = byValue(value)
      def decode(raw: String): Option[A] = byName.get(raw)

end StorageCodec

/**
  * A reactive variable backed by browser storage (localStorage or sessionStorage).
  *
  * Changes are automatically persisted to storage and synchronized across browser tabs via storage
  * events.
  */
class StorageVar[A] private (
    key: String,
    default: A,
    backend: LocalStorageBackend,
    codec: StorageCodec[A]
) extends RxVar[A](StorageVar.load(backend, key, default, codec)):

  // An empty prefix keeps the raw key, so values stored by earlier versions stay readable
  def this(key: String, default: A, storage: dom.Storage, codec: StorageCodec[A]) = this(
    key,
    default,
    LocalStorageBackend("", storage),
    codec
  )

  // Follow updates, removals, and clears from other tabs
  private val watching =
    backend.watch(key) { () =>
      super.update(_ => StorageVar.load(backend, key, default, codec), force = true)
    }

  override def update(updater: A => A, force: Boolean = false): Unit =
    val before = get
    var done   = false
    try
      super.update(updater, force)
      done = true
    finally
      // A subscribed Rx.computed that misuses state throws here after the value was set
      if done || before != get then
        backend.write(key, codec.encode(get))

  /**
    * Remove the key from storage and reset to default value.
    */
  def clear(): Unit =
    checkWrite()
    backend.remove(key)
    super.update(_ => default, force = true)

  /**
    * Stop listening for storage events. Called automatically when this RxVar is cancelled.
    */
  def dispose(): Unit = watching.cancel

  /**
    * Override stop to also dispose the storage listener.
    */
  override def stop(): Unit =
    dispose()
    super.stop()

end StorageVar

object StorageVar:
  private def load[A](
      backend: LocalStorageBackend,
      key: String,
      default: A,
      codec: StorageCodec[A]
  ): A = backend.read(key).flatMap(codec.decode).getOrElse(default)

/**
  * Reactive localStorage and sessionStorage bindings.
  *
  * Usage:
  * {{{
  *   // Persistent theme preference
  *   val theme = Storage.local("theme", "light")
  *   html(
  *     cls -> theme,
  *     button(onclick -> { () => theme := "dark" }, "Dark Mode")
  *   )
  *
  *   // Session-only data
  *   val sessionToken = Storage.session("token", "")
  * }}}
  */
object Storage:
  /**
    * Create a reactive variable backed by localStorage.
    *
    * The value is automatically persisted when changed and synchronized across browser tabs.
    *
    * @param key
    *   The localStorage key
    * @param default
    *   Default value if the key doesn't exist
    */
  def local[A](key: String, default: A)(using codec: StorageCodec[A]): StorageVar[A] = StorageVar(
    key,
    default,
    dom.window.localStorage,
    codec
  )

  /**
    * Create a reactive variable backed by sessionStorage.
    *
    * The value is persisted only for the duration of the browser session.
    *
    * @param key
    *   The sessionStorage key
    * @param default
    *   Default value if the key doesn't exist
    */
  def session[A](key: String, default: A)(using codec: StorageCodec[A]): StorageVar[A] = StorageVar(
    key,
    default,
    dom.window.sessionStorage,
    codec
  )

  /**
    * Remove a key from localStorage.
    */
  def removeLocal(key: String): Unit = dom.window.localStorage.removeItem(key)

  /**
    * Remove a key from sessionStorage.
    */
  def removeSession(key: String): Unit = dom.window.sessionStorage.removeItem(key)

  /**
    * Clear all localStorage.
    */
  def clearLocal(): Unit = dom.window.localStorage.clear()

  /**
    * Clear all sessionStorage.
    */
  def clearSession(): Unit = dom.window.sessionStorage.clear()

end Storage
