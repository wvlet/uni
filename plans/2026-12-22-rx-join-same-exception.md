# Keep a failure when two join or zip inputs report the same exception

## Goals

- `join` and `zip` always deliver a failure of their inputs. Two inputs often share an exception, since they may derive from one failed stream.

## Background

- The operators combine the inputs' errors with `addSuppressed`, which throws `IllegalArgumentException` when an exception is added to itself.
- Reproduced: the source sees that exception. For an `OnFailure`, the operator is already marked as completed, so the subscriber never gets an end.
- Each repeated report also adds the same suppressed exception again.

## Design

Lane: Express. A bug fix with a clear diagnosis, and no change to an always-gate area.

- Add each other exception once, by identity, and never an exception to itself.
- The first input's exception stays the reported one, and it is still combined outside the operator's lock.
- `RxResource` combines a body's and a release's errors the same way, so it uses the same helper.
- Tests cover join and zip with shared and different exceptions on JVM, JS, and Native.

## Alternatives and Why Not?

- **Wrap the errors in a new exception.** Handlers that match on the original type would stop matching.
