# Resource management

`Control.withResource` passes a resource to your function and closes the resource afterward, even
when the function throws. It works with any `AutoCloseable`.

## Close one resource

```scala
import wvlet.uni.control.Control

Control.withResource(openFile("data.txt")) { file =>
  processFile(file)
} // File is automatically closed
```

## Close several resources

`withResources` closes both resources in the order given. It closes the second one even when the
first one fails to close:

```scala
Control.withResources(
  openDatabase(),
  openFile("config.txt")
) { (db, file) =>
  processWithResources(db, file)
}
```

## Use any AutoCloseable

```scala
import java.io.{BufferedReader, FileReader}

Control.withResource(BufferedReader(FileReader("data.txt"))) { reader =>
  reader.lines().forEach(println)
}
```

## Handle errors

The resource is closed before the exception reaches your `catch`:

```scala
try
  Control.withResource(openFile("data.txt")) { file =>
    if someCondition then
      throw RuntimeException("Processing failed")
    processFile(file)
  }
catch
  case e: RuntimeException =>
    // Handle error, file is already closed
    logger.error("Error", e)
```

## Close a resource inside Rx

```scala
import wvlet.uni.rx.Rx

def readLines(path: String): Rx[String] =
  Rx.single {
    Control.withResource(scala.io.Source.fromFile(path)) { source =>
      source.getLines().toList
    }
  }.flatMap(lines => Rx.fromSeq(lines))
```

## Close application resources with Design

For resources that live as long as the application, bind them in a [`Design`](../core/design) and
close them with a shutdown hook:

```scala
import wvlet.uni.design.Design

val design = Design.newDesign
  .bindSingleton[DatabasePool]
  .onStart(_.initialize())
  .onShutdown(_.close())

design.withSession { session =>
  val pool = session.build[DatabasePool]
  // Pool is initialized and will be closed
}
```
