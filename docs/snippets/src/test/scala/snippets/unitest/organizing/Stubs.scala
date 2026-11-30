/* Names the organizing.md snippets use without defining them. */
package snippets.unitest.organizing

// Fragments that use names an earlier `test` fence imported: a test fence is its own class, so its
// imports do not reach later fences
export wvlet.uni.test.{defined, empty}

// Test control
def fetchFromNetwork(): String = "expected"
def computeLocally(): Int      = 42
val setupComplete: Boolean     = true
def runTest(): Unit            = ()
