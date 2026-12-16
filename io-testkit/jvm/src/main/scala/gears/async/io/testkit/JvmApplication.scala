package gears.async.io
package testkit

/** Builds command lines that run a main class as a separate process, on the JVM running the suite. */
object JvmApplication {

  /** The command line that runs `mainClass`, with the JVM `options`, on the class path `suite` was loaded from. */
  def command(suite: Class[?], mainClass: String, options: String*): List[String] = {
    val launcher = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString
    List(launcher) ++ options ++ List("-cp", classpath(suite), mainClass)
  }

  // The suite's class path: from its class loaders (how a build tool loads a suite) plus `java.class.path`.
  private def classpath(suite: Class[?]): String = {
    def loaders(loader: ClassLoader | Null): List[ClassLoader] =
      if loader == null then Nil else loader :: loaders(loader.getParent)
    val loaded = loaders(suite.getClassLoader).flatMap {
      case urls: java.net.URLClassLoader => urls.getURLs.toList.map(url => java.nio.file.Path.of(url.toURI).toString)
      case _                             => Nil
    }
    (loaded :+ System.getProperty("java.class.path")).distinct.mkString(java.io.File.pathSeparator)
  }
}
