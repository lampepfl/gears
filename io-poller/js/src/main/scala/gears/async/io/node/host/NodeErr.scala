package gears.async.io.node.host

import scala.scalajs.js

/** Translates Node.js / JavaScript errors into `java.io.IOException`s. */
private[node] object NodeErr {

  /** Converts a Node.js error object or JS exception into an `IOException` preserving its message. */
  def io(error: Any): java.io.IOException = error match {
    case failure: java.io.IOException                    => failure
    case js.JavaScriptException(inner)                   => io(inner)
    case other if other == null || js.isUndefined(other) =>
      new java.io.IOException("Node reported a failure, and not what it was")
    case other =>
      val message = other.asInstanceOf[js.Dynamic].message
      new java.io.IOException(if js.typeOf(message) == "string" then message.asInstanceOf[String]
      else String.valueOf(other))
  }

  /** Returns `true` if a Node callback's `error` argument is non-null and defined. */
  def failed(error: js.Dynamic): Boolean = error != null && !js.isUndefined(error)

  /** Executes `body`, converting any thrown JavaScript exception into an `IOException`. */
  inline def guard[T](inline body: T): T =
    try body
    catch case js.JavaScriptException(error) => throw io(error)
}
