# Limit the total time of the catalog token request on the JVM

## Problem

- On the JVM, the read timeout of a sync request ends when the response head arrives. A token endpoint that sends its body slowly can hold the call forever.
- `OAuth2ClientCredentials.token` holds its lock during the request, so every other caller of the same catalog client waits too.

## Design

- `JavaHttpChannel.sendCapped`, which only the token request uses, limits the whole call to `readTimeoutMillis`, as Scala Native does.
- When the time is up, a timer closes the body, and the call fails with `HttpTimeoutException`, as for a slow response head.
- Other sync requests keep their timeouts, since a total limit would stop long downloads.
