# SettingStore

`SettingStore` keeps user settings, such as a theme, recent files, or window size, across restarts.
It is an `RxVar`. Read it with `get`, change it with `set` or `update`, and subscribe to it like
any other Rx value. Each change is saved as JSON with [Weaver](./weaver).

If you have used the `persist` middleware of zustand in a JavaScript app, `SettingStore` has the
same parts: a reactive store, a storage backend, a version number, and migrations.

```scala
import wvlet.uni.util.settings.SettingStore
import wvlet.uni.weaver.Weaver

case class AppSettings(theme: String = "light", fontSize: Int = 14) derives Weaver

val settings = SettingStore.of[AppSettings].withAppName("my-app").load()

settings.get.theme                      // "light" on the first run
settings.update(_.copy(theme = "dark")) // saved to ~/.config/my-app/settings.json

// Subscribe to one field, as with a zustand selector
val cancelable = settings.map(_.fontSize).subscribe { size => println(s"font size: ${size}") }
```

Start from `SettingStore.of[A]`, chain `withXXX(...)` options, and finish with `load(fileName)`.
`load()` reads `settings.json`. Pass another name to keep a second file.

The store starts from the default values of the case class. To start from another value, or for a
type with a field that has no default value, use `withDefault(...)`:

```scala
case class Credentials(user: String, token: String) derives Weaver

val credentials = SettingStore
  .of[Credentials]
  .withAppName("my-app")
  .withDefault(Credentials("guest", ""))
  .load("credentials.json") // ~/.config/my-app/credentials.json
```

## Where settings are stored

| Platform | Default storage |
|----------|-----------------|
| JVM, Scala Native, Node.js | `~/.config/<app>/<fileName>`, or `$XDG_CONFIG_HOME/<app>/<fileName>` when that variable is set |
| Browser (Scala.js) | `localStorage`, under the item key `<app>/<fileName>` |

To use another directory, call `withLocation`:

```scala
import wvlet.uni.io.IOPath
import wvlet.uni.util.settings.SettingLocation

// ~/Library/Application Support/my-app on macOS, %APPDATA%\my-app on Windows
val osConfig = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withLocation(SettingLocation.OSConfig)
  .load()

// <project>/.my-app/, for settings that belong to one project
val project = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withLocation(SettingLocation.Project(IOPath("/work/my-project")))
  .load()

// Any explicit directory
val custom = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withLocation(SettingLocation.Directory(IOPath("/etc/my-app")))
  .load()
```

A crash during a write never leaves a partly written settings file.

## Schema changes

The stored file records a schema version:

```json
{"version": 2, "state": {"theme": "dark", "fontSize": 14}}
```

- To add a field, give it a default value in the case class. Older files load, and the new
  field takes its default.
- To remove a field, delete it. The store ignores unknown fields in the stored file.
- To rename or reshape a field, raise the version and convert the old JSON in `withMigrate`.
  The store writes the migrated value back, so each migration runs once.

```scala
import wvlet.uni.json.JSON.{JSONObject, JSONValue}

val migrating = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withVersion(2)
  .withMigrate { (state: JSONValue, fromVersion: Int) =>
    state match
      // Version 1 called the field "colorScheme"
      case JSONObject(fields) if fromVersion < 2 =>
        JSONObject(fields.map {
          case ("colorScheme", v) =>
            "theme" -> v
          case other =>
            other
        })
      case other =>
        other
  }
  .load()
```

If `SettingStore` cannot read the stored data, it logs a warning and starts from the default value.
It renames the unreadable file to `<fileName>.corrupt-<timestamp>`, so you can inspect it.

## Changes from other processes

By default, a store reads its value once, when you create it. With `withWatchChanges(true)`, it
also reloads when another process changes the file, or when another browser tab changes
`localStorage`:

```scala
val shared = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withWatchChanges(true)
  .load()
// Call shared.stop() to stop watching
```

## Tests

To keep tests away from the real settings directory, use `InMemoryStoreBackend`:

```scala
import wvlet.uni.util.settings.InMemoryStoreBackend

val inMemory = SettingStore
  .of[AppSettings]
  .withAppName("my-app")
  .withBackend(InMemoryStoreBackend())
  .load()
```

`withBackend` also accepts your own `StoreBackend`, such as one that stores settings in a
database.
