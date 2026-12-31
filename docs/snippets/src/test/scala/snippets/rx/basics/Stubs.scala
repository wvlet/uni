/* Names the basics.md snippets use without defining them. */
package snippets.rx.basics

// Imported by an earlier fence; a `reset` fence starts without imports
export wvlet.uni.rx.Rx

val stream: Rx[Int]             = Rx.fromSeq(1 to 3)
def expensiveComputation(): Int = 1
def computeValue(): Int         = 1
def processValue(v: Int): Unit  = ()
def info(message: Any): Unit    = ()
