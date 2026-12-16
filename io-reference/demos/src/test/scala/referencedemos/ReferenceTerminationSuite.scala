package referencedemos

import gears.async.io.testkit.JvmApplication
import gears.async.io.testkit.TerminationContract

class ReferenceTerminationSuite extends TerminationContract {
  def application: List[String] = JvmApplication.command(getClass, "referencedemos.ReferenceDemos")
  def backends: List[String] = ReferenceDemos.backends.names.toList
}
