package eventpollingdemos

import gears.async.io.testkit.TerminationContract

class EventPollingTerminationSuite extends TerminationContract {
  def application: List[String] = List(LinkedDemos.path)
  def backends: List[String] = List("eventpolling")
}
