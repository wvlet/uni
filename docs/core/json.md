# JSON

`wvlet.uni.json` parses JSON and JSONC into `JSONValue` trees, reads values by path, and writes JSON
and YAML. To map JSON to case classes, use [Weaver](./weaver).

## Parsing JSON

```scala
import wvlet.uni.json.*

val jsonString = """
{
  "user": {
    "id": 123,
    "name": "Alice",
    "email": "alice@example.com"
  },
  "posts": [
    {"id": 1, "title": "Hello World"},
    {"id": 2, "title": "Scala Tips"}
  ]
}
"""

val json = JSON.parse(jsonString)
```

## Extracting values

### Direct access

```scala
// Access nested values
val userId = json("user")("id").toLongValue      // 123
val userName = json("user")("name").toStringValue // "Alice"

// Access array elements
val firstPost = json("posts")(0)("title").toStringValue // "Hello World"
```

### Path navigation

To read values by path, use `/`:

```scala
val email = (json / "user" / "email").toStringValue
// "alice@example.com"

// Navigate into arrays
val titles = (json / "posts" / "title").values
// Seq("Hello World", "Scala Tips")
```

### Optional values

```scala
// `/` returns an empty Seq when a field is missing
val maybeEmail: Option[String] = (json / "user" / "email").headOption.map(_.toStringValue)
```

## Value types

Match on the `JSONValue` subtypes:

```scala
import wvlet.uni.json.JSON.*

json match
  case JSONObject(fields) => // Object with fields (Seq[(String, JSONValue)])
  case JSONArray(items) => // Array of values
  case JSONString(s) => // String value
  case JSONLong(n) => // Integer value
  case JSONDouble(d) => // Floating point
  case JSONBoolean(b) => // Boolean
  case _: JSONNull => // Null value
```

## Creating JSON

### Building values

```scala
import wvlet.uni.json.JSON.*

val userJson = JSONObject(Seq(
  "id" -> JSONLong(456),
  "name" -> JSONString("Bob"),
  "active" -> JSONBoolean(true),
  "scores" -> JSONArray(IndexedSeq(
    JSONLong(95),
    JSONLong(87),
    JSONLong(92)
  ))
))
```

### Converting to a string

```scala
val jsonStr = userJson.toJSON
// {"id":456,"name":"Bob","active":true,"scores":[95,87,92]}
```

## Working with arrays

```scala
val posts = json("posts")

// Get all items as IndexedSeq[JSONValue]
val allPosts = posts.toArrayValue

// Map over items
val postTitles = allPosts.map(p => p("title").toStringValue)

// Filter items
val filteredPosts = allPosts.filter(p =>
  p("id").toLongValue > 1
)
```

## Error handling

`JSON.parse` throws `JSONParseException` for invalid input:

```scala
try
  val json = JSON.parse(invalidJson)
catch
  case e: JSONParseException =>
    println(s"Parse error: ${e.getMessage}")
```

## JSONC support

`JSON.parse` also reads [JSONC](https://jsonc.org/) (JSON with comments). It accepts line comments (`//`), block comments (`/* */`), and trailing commas:

```scala
val config = JSON.parse("""
{
  // Database configuration
  "host": "localhost", // server address
  "port": 5432,
  "options": {
    /* Connection pool settings */
    "minConnections": 5,
    "maxConnections": 20,
  }
}
""")
```

### Keeping comments

The parser attaches comments to value nodes, so `JSON.format` can write them back:

```scala
val v = JSON.parse("""{
  "key": "value" // important
}""")

// Comments are attached to nearby value nodes
val keyVal = v("key")
keyVal.trailingComment // Some(JSONComment("// important"))

// toJSON outputs valid JSON (no comments)
v.toJSON // {"key":"value"}

// JSON.format pretty-prints with comments
JSON.format(v)
// {
//   "key": "value" // important
// }
```

A comment on its own line goes to `leadingComments` of the next value. A comment at the end of a
line goes to `trailingComment` of the value before it.

## YAML output

To convert JSON to YAML, call `YAMLFormatter.toYaml`:

```scala
import wvlet.uni.json.YAMLFormatter

// toYaml takes a JSON string or a JSONValue, and the YAML reads back as the same value
val yaml = YAMLFormatter.toYaml(jsonString)
// user:
//   id: 123
//   name: Alice
//   email: alice@example.com
```
