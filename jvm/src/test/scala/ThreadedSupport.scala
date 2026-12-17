package gears.async

/** The support that the tests of threads stand in for, and its scheduler: the JVM's. */
private[async] object ThreadedSupport:
  val support: VThreadSupport.type = VThreadSupport
  val scheduler: support.Scheduler = VThreadScheduler
