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
package wvlet.uni.rx

/**
  * Observable event types. http://reactivex.io/documentation/observable.html
  */
sealed trait RxEvent

case class OnNext(v: Any) extends RxEvent

/**
  * An error that the stream continues past, such as a throwing `map` function. It never ends a
  * stream: an [[OnEnd]] does.
  */
case class OnError(e: Throwable) extends RxEvent

/**
  * The end of a stream: [[OnCompletion]] when it completed, [[OnFailure]] when it failed. A stream
  * reports at most one end, after its last value. Match `case e: OnEnd` when only the end matters:
  *
  * {{{
  *   case OnCompletion => // completed
  *   case OnFailure(e) => // ended with a failure
  * }}}
  */
sealed trait OnEnd extends RxEvent

/**
  * The stream completed. It carries no value: values arrive only as [[OnNext]] (use `lastOption`
  * for the last one).
  *
  * Keep this a case object: as a case class, an old `case OnCompletion =>` still compiles (with
  * only a warning) and never matches.
  */
case object OnCompletion extends OnEnd

/**
  * The stream ended with a failure, such as a failed source (`RxVar.setException`, a failed
  * `Rx.future`, `Rx.exception`). Unlike [[OnError]], nothing follows it.
  */
case class OnFailure(e: Throwable) extends OnEnd

/**
  * The events `RxRunner.run` and `runOnce` deliver: they stop at the first error, which arrives as
  * the stream's end, `OnFailure(e)`, so a handler never sees an [[OnError]].
  */
type RxRunEvent = OnNext | OnEnd
