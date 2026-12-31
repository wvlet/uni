/* Names the resource.md snippets use without defining them. */
package snippets.control.resource

import java.io.StringReader

val logger                                                       = wvlet.uni.log.Logger("snippets")
val someCondition: Boolean                                       = false
def openFile(name: String): StringReader                         = StringReader(name)
def openDatabase(): Database                                     = Database()
def processFile(file: StringReader): Unit                        = ()
def processWithResources(db: Database, file: StringReader): Unit = ()

class Database extends AutoCloseable:
  def close(): Unit = ()

class DatabasePool extends AutoCloseable:
  def initialize(): Unit = ()
  def close(): Unit      = ()
