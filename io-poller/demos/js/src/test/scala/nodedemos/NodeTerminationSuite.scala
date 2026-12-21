package nodedemos

import gears.async.io.testkit.TerminationContract

import scala.scalajs.js

class NodeTerminationSuite extends TerminationContract {
  // The same Node executable and options that run this suite, which the linked application needs too.
  def application: List[String] = {
    val process = js.Dynamic.global.process
    val options = process.execArgv.asInstanceOf[js.Array[String]].toList
    List(process.execPath.asInstanceOf[String]) ++ options ++ List(LinkedDemos.path)
  }
  override def node: String = js.Dynamic.global.process.execPath.asInstanceOf[String]
  def backends: List[String] = NodeDemos.backends.names.toList
}
