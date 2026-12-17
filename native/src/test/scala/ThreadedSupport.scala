package gears.async

import gears.async.default.DefaultSupport

/** The support that the tests of threads stand in for, and its scheduler: Native's. */
private[async] object ThreadedSupport:
  val support: DefaultSupport.type = DefaultSupport
  val scheduler: support.Scheduler = DefaultSupport
