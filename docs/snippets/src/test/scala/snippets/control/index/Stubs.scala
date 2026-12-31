/* Names the index.md snippets use without defining them. */
package snippets.control.index

import java.io.StringReader

def callExternalService(): String           = "ok"
def riskyOperation(): String                = "ok"
def openConnection(): StringReader          = StringReader("")
def useConnection(conn: StringReader): Unit = ()
