# Keep Map entries apart in rpc_args

## Goals

- `rpc_args` shows every entry of a `Map` whose keys are not simple values. Today such keys are logged as their class name, so entries replace each other.
- Nothing that `@secret` hides today is logged.

## Design

- Lane: Express. A small fix in the log output, and the direction is pre-approved.
- Such a key is logged as the JSON of its inspected fields, through the same walk as values, so `@secret` fields are left out.
- Keys that still look the same, because they differ only in a secret or can't be inspected, get ` #2`, ` #3`, and so on.
- Simple keys (strings, numbers, enum cases) don't change.

## Alternatives and Why Not?

- Log such a map as a list of key and value pairs: the type of the field would depend on its keys.
- A hash of the key: it would leak a fingerprint of the secret.
