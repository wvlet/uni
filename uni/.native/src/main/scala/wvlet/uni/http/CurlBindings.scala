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
package wvlet.uni.http

import scala.scalanative.libc.stdlib
import scala.scalanative.libc.string
import scala.scalanative.unsafe.*
import scala.scalanative.unsigned.*

/**
  * Scala Native bindings for libcurl.
  *
  * Provides low-level access to libcurl functions for making HTTP requests. Requires libcurl 7.56.0
  * or newer to be installed on the system.
  *
  * @see
  *   https://curl.se/libcurl/c/
  */
object CurlBindings:

  /**
    * Opaque handle for a curl easy session
    */
  type CURL = Ptr[Byte]

  /**
    * Opaque handle for a curl multi session
    */
  type CURLM = Ptr[Byte]

  /**
    * `CURLMsg` from `curl_multi_info_read`: (msg, easy_handle, data). `data` is a union of `void*`
    * and the transfer's `CURLcode` result.
    */
  type CURLMsg = CStruct3[CInt, CURL, Ptr[Byte]]

  /**
    * Linked list structure for headers and other string lists
    */
  type CurlSlist = CStruct2[CString, Ptr[Byte]]

  // Return codes
  final val CURLE_OK: CInt                       = 0
  final val CURLE_UNSUPPORTED_PROTOCOL: CInt     = 1
  final val CURLE_FAILED_INIT: CInt              = 2
  final val CURLE_URL_MALFORMAT: CInt            = 3
  final val CURLE_COULDNT_RESOLVE_PROXY: CInt    = 5
  final val CURLE_COULDNT_RESOLVE_HOST: CInt     = 6
  final val CURLE_COULDNT_CONNECT: CInt          = 7
  final val CURLE_OPERATION_TIMEDOUT: CInt       = 28
  final val CURLE_SSL_CONNECT_ERROR: CInt        = 35
  final val CURLE_PEER_FAILED_VERIFICATION: CInt = 60

  // Global init flags
  final val CURL_GLOBAL_DEFAULT: Long = 3L

  // CURLOPT options (using actual libcurl values)
  final val CURLOPT_URL: CInt               = 10002
  final val CURLOPT_POSTFIELDS: CInt        = 10015
  final val CURLOPT_CUSTOMREQUEST: CInt     = 10036
  final val CURLOPT_WRITEDATA: CInt         = 10001
  final val CURLOPT_HEADERDATA: CInt        = 10029
  final val CURLOPT_HTTPHEADER: CInt        = 10023
  final val CURLOPT_CONNECTTIMEOUT_MS: CInt = 156
  final val CURLOPT_TIMEOUT_MS: CInt        = 155
  final val CURLOPT_FOLLOWLOCATION: CInt    = 52
  final val CURLOPT_MAXREDIRS: CInt         = 68
  final val CURLOPT_POST: CInt              = 47
  final val CURLOPT_POSTFIELDSIZE: CInt     = 60
  final val CURLOPT_HTTPGET: CInt           = 80
  final val CURLOPT_NOBODY: CInt            = 44
  final val CURLOPT_HTTP_VERSION: CInt      = 84
  final val CURLOPT_WRITEFUNCTION: CInt     = 20011
  final val CURLOPT_HEADERFUNCTION: CInt    = 20079
  final val CURLOPT_ACCEPT_ENCODING: CInt   = 10102
  final val CURLOPT_NOSIGNAL: CInt          = 99
  // libcurl 7.54.0+
  final val CURLOPT_SUPPRESS_CONNECT_HEADERS: CInt = 265

  // CURLINFO codes
  final val CURLINFO_RESPONSE_CODE: CInt      = 0x200002
  final val CURLINFO_PRETRANSFER_TIME_T: CInt = 0x600000 + 53

  // Multi interface
  final val CURLM_OK: CInt     = 0
  final val CURLMSG_DONE: CInt = 1

  // HTTP version options
  final val CURL_HTTP_VERSION_1_1: Long = 2L

  @link("curl")
  @extern
  private[http] object Extern:
    @name("curl_global_init")
    def globalInit(flags: Long): CInt = extern

    @name("curl_global_cleanup")
    def globalCleanup(): Unit = extern

    @name("curl_easy_init")
    def easyInit(): CURL = extern

    @name("curl_easy_cleanup")
    def easyCleanup(curl: CURL): Unit = extern

    // `@blocking` parks this thread at a GC safepoint while curl waits on the network. Without it,
    // a stop-the-world GC (Immix/Commix) waits for this thread until curl returns; when the server
    // runs in the same process, the server stalls in that GC and the request can never complete.
    // Safe because the write/header callbacks only touch malloc'd buffers, not the GC heap.
    @blocking
    @name("curl_easy_perform")
    def easyPerform(curl: CURL): CInt = extern

    @name("curl_multi_init")
    def multiInit(): CURLM = extern

    @name("curl_multi_cleanup")
    def multiCleanup(multi: CURLM): CInt = extern

    @name("curl_multi_add_handle")
    def multiAddHandle(multi: CURLM, curl: CURL): CInt = extern

    @name("curl_multi_remove_handle")
    def multiRemoveHandle(multi: CURLM, curl: CURL): CInt = extern

    // Runs the transfer as far as it can without blocking, so it needs no `@blocking`; callbacks
    // run inside it
    @name("curl_multi_perform")
    def multiPerform(multi: CURLM, runningHandles: Ptr[CInt]): CInt = extern

    // Waits on the network; `@blocking` for the same reason as `curl_easy_perform`. No callback runs
    // inside it. (`curl_multi_poll` would need libcurl 7.66.)
    @blocking
    @name("curl_multi_wait")
    def multiWait(
        multi: CURLM,
        extraFds: Ptr[Byte],
        extraNfds: CUnsignedInt,
        timeoutMs: CInt,
        numfds: Ptr[CInt]
    ): CInt = extern

    @name("curl_multi_info_read")
    def multiInfoRead(multi: CURLM, msgsInQueue: Ptr[CInt]): Ptr[CURLMsg] = extern

    @name("curl_multi_strerror")
    def multiStrerror(code: CInt): CString = extern

    // curl_easy_setopt / curl_easy_getinfo are C variadic functions that Scala Native cannot call
    // correctly (a fixed-arity extern uses the wrong calling convention for the variadic arg, and a
    // CVarArg* extern doesn't pass it through on this toolchain) — curl then reads garbage for the
    // value (a valid URL becomes CURLE_URL_MALFORMAT). These resolve to fixed-arity C shims in
    // src/main/resources/scala-native/uni_curl_shim.c, which forward to the real variadic functions.
    def uni_curl_easy_setopt_ptr(curl: CURL, option: CInt, value: Ptr[Byte]): CInt = extern
    def uni_curl_easy_setopt_long(curl: CURL, option: CInt, value: Long): CInt     = extern
    def uni_curl_easy_getinfo_long(curl: CURL, info: CInt, value: Ptr[Long]): CInt = extern

    // Thread-local SIGPIPE guard, also in uni_curl_shim.c (see withSigpipeBlocked)
    def uni_curl_sigpipe_block(): CInt                   = extern
    def uni_curl_sigpipe_unblock(wasBlocked: CInt): Unit = extern

    @name("curl_easy_strerror")
    def easyStrerror(code: CInt): CString = extern

    @name("curl_slist_append")
    def slistAppend(list: Ptr[CurlSlist], string: CString): Ptr[CurlSlist] = extern

    @name("curl_slist_free_all")
    def slistFreeAll(list: Ptr[CurlSlist]): Unit = extern

    @name("curl_version")
    def version(): CString = extern

  end Extern

  // Wrapper functions
  def curl_global_init(flags: Long): CInt = Extern.globalInit(flags)
  def curl_global_cleanup(): Unit         = Extern.globalCleanup()
  def curl_easy_init(): CURL              = Extern.easyInit()
  def curl_easy_cleanup(curl: CURL): Unit = Extern.easyCleanup(curl)
  def curl_easy_perform(curl: CURL): CInt = Extern.easyPerform(curl)

  def curl_multi_init(): CURLM                                 = Extern.multiInit()
  def curl_multi_cleanup(multi: CURLM): CInt                   = Extern.multiCleanup(multi)
  def curl_multi_add_handle(multi: CURLM, curl: CURL): CInt    = Extern.multiAddHandle(multi, curl)
  def curl_multi_remove_handle(multi: CURLM, curl: CURL): CInt = Extern.multiRemoveHandle(
    multi,
    curl
  )

  def curl_multi_perform(multi: CURLM, runningHandles: Ptr[CInt]): CInt = Extern.multiPerform(
    multi,
    runningHandles
  )

  def curl_multi_wait(multi: CURLM, timeoutMs: CInt, numfds: Ptr[CInt]): CInt = Extern.multiWait(
    multi,
    null,
    0.toUInt,
    timeoutMs,
    numfds
  )

  def curl_multi_info_read(multi: CURLM, msgsInQueue: Ptr[CInt]): Ptr[CURLMsg] = Extern
    .multiInfoRead(multi, msgsInQueue)

  def curl_multi_strerror(code: CInt): CString = Extern.multiStrerror(code)

  def curl_easy_setopt_long(curl: CURL, option: CInt, parameter: Long): CInt = Extern
    .uni_curl_easy_setopt_long(curl, option, parameter)

  def curl_easy_setopt_ptr(curl: CURL, option: CInt, parameter: Ptr[Byte]): CInt = Extern
    .uni_curl_easy_setopt_ptr(curl, option, parameter)

  def curl_easy_setopt_str(curl: CURL, option: CInt, parameter: CString): CInt = Extern
    .uni_curl_easy_setopt_ptr(curl, option, parameter.asInstanceOf[Ptr[Byte]])

  def curl_easy_setopt_callback(
      curl: CURL,
      option: CInt,
      parameter: CFuncPtr4[Ptr[Byte], CSize, CSize, Ptr[Byte], CSize]
  ): CInt = Extern.uni_curl_easy_setopt_ptr(
    curl,
    option,
    CFuncPtr.toPtr(parameter).asInstanceOf[Ptr[Byte]]
  )

  def curl_easy_setopt_slist(curl: CURL, option: CInt, parameter: Ptr[CurlSlist]): CInt = Extern
    .uni_curl_easy_setopt_ptr(curl, option, parameter.asInstanceOf[Ptr[Byte]])

  def curl_easy_getinfo_long(curl: CURL, info: CInt, result: Ptr[Long]): CInt = Extern
    .uni_curl_easy_getinfo_long(curl, info, result)

  /**
    * Run `body` with SIGPIPE blocked on this thread, discarding any SIGPIPE it raises.
    *
    * Every transfer sets `CURLOPT_NOSIGNAL`, which libcurl requires in multithreaded programs.
    * Without it, curl ignores SIGPIPE by swapping the process-wide disposition around each call,
    * which races between threads. With it, curl leaves SIGPIPE alone, yet curl 7.x with OpenSSL
    * still writes TLS records with a plain `send`, which raises SIGPIPE on Linux when the peer has
    * closed. Blocking the signal on this thread only turns that write into an EPIPE error, without
    * touching the rest of the process. A no-op on Windows, which has no SIGPIPE.
    */
  def withSigpipeBlocked[A](body: => A): A =
    val wasBlocked = Extern.uni_curl_sigpipe_block()
    try body
    finally Extern.uni_curl_sigpipe_unblock(wasBlocked)

  def curl_easy_strerror(code: CInt): CString = Extern.easyStrerror(code)
  def curl_slist_append(list: Ptr[CurlSlist], str: CString): Ptr[CurlSlist] = Extern.slistAppend(
    list,
    str
  )

  def curl_slist_free_all(list: Ptr[CurlSlist]): Unit = Extern.slistFreeAll(list)
  def curl_version(): CString                         = Extern.version()

end CurlBindings

/**
  * Callback functions and helpers for curl operations
  */
object CurlCallbacks:
  import CurlBindings.*

  /**
    * Write callback type for curl
    */
  type WriteCallback = CFuncPtr4[Ptr[Byte], CSize, CSize, Ptr[Byte], CSize]

  /**
    * Buffer for accumulating response data. Structure: (data pointer, current size, capacity)
    */
  type ResponseBuffer = CStruct3[Ptr[Byte], Long, Long]

  /**
    * Write callback for collecting response data
    */
  val writeCallback: WriteCallback =
    (ptr: Ptr[Byte], size: CSize, nmemb: CSize, userdata: Ptr[Byte]) =>
      val realSize = size * nmemb
      if userdata != null && realSize.toLong > 0L then
        val buffer = userdata.asInstanceOf[Ptr[ResponseBuffer]]
        appendToBuffer(buffer, ptr, realSize.toLong)
      realSize

  /**
    * Header callback for collecting response headers
    */
  val headerCallback: WriteCallback =
    (ptr: Ptr[Byte], size: CSize, nmemb: CSize, userdata: Ptr[Byte]) =>
      val realSize = size * nmemb
      if userdata != null && realSize.toLong > 0L then
        val buffer = userdata.asInstanceOf[Ptr[ResponseBuffer]]
        appendToBuffer(buffer, ptr, realSize.toLong)
      realSize

  private def appendToBuffer(buffer: Ptr[ResponseBuffer], data: Ptr[Byte], size: Long): Unit =
    val currentSize = buffer._2
    val currentCap  = buffer._3
    val newSize     = currentSize + size

    if newSize > currentCap then
      val newCap  = math.max(newSize * 2, 1024L)
      val newData = stdlib.malloc(newCap.toCSize)
      val oldData = buffer._1

      if currentSize > 0 && oldData != null then
        string.memcpy(newData, oldData, currentSize.toCSize)
        stdlib.free(oldData)

      buffer._1 = newData
      buffer._3 = newCap

    string.memcpy(buffer._1 + currentSize, data, size.toCSize)
    buffer._2 = newSize

  def allocResponseBuffer(): Ptr[ResponseBuffer] =
    val buffer = stdlib.malloc(sizeof[ResponseBuffer]).asInstanceOf[Ptr[ResponseBuffer]]
    buffer._1 = null
    buffer._2 = 0L
    buffer._3 = 0L
    buffer

  def freeResponseBuffer(buffer: Ptr[ResponseBuffer]): Unit =
    if buffer != null then
      if buffer._1 != null then
        stdlib.free(buffer._1)
      stdlib.free(buffer.asInstanceOf[Ptr[Byte]])

  def getBufferData(buffer: Ptr[ResponseBuffer]): Array[Byte] =
    if buffer == null || buffer._1 == null || buffer._2 == 0L then
      Array.empty[Byte]
    else
      val size  = buffer._2.toInt
      val bytes = new Array[Byte](size)
      var i     = 0
      while i < size do
        bytes(i) = !(buffer._1 + i)
        i += 1
      bytes

  /**
    * Copy out the buffered data and empty the buffer, keeping its allocation for reuse.
    */
  def takeBufferData(buffer: Ptr[ResponseBuffer]): Array[Byte] =
    val bytes = getBufferData(buffer)
    buffer._2 = 0L
    bytes

  def getBufferString(buffer: Ptr[ResponseBuffer]): String =
    new String(getBufferData(buffer), "UTF-8")

end CurlCallbacks
