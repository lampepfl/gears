package gears.async.io.internal

/** The JVM hears the signals that tell the process to end on a thread of its own, and runs the shutdown hooks: there is
  * nothing to do here. See the Scala Native one.
  */
private[internal] object TerminationSignals {
  def listen(): Unit = ()
}
