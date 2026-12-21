package niodemos

import gears.async.io.testkit.JvmApplication
import gears.async.io.testkit.TerminationContract

class NioTerminationSuite extends TerminationContract {
  // `nio-pool` needs the option: its pool carries the virtual threads.
  def application: List[String] =
    JvmApplication.command(getClass, "niodemos.NioDemos", "--add-opens=java.base/java.lang=ALL-UNNAMED")
  def backends: List[String] = NioDemos.backends.names.toList
}
