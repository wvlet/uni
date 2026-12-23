# Log sealed-trait contents in rpc_args

## Goals

- An RPC argument or field typed as a sealed trait is logged with its fields, not only its class name.
- `@secret` fields of the subtypes stay out of the log.

## Background

- `rpc_args` follows the `Surface` of the method, so that it knows which fields are `@secret`. A `Surface` of a sealed trait does not say which subtypes exist, so their fields are unknown and the value is logged as its class name.
- Enums with parameterized cases already list the surfaces of their cases.

## Design

- Lane: Standard, pre-approved. It adds a member to `Surface` and shows more in the access log.
- `Surface.subtypes` lists the surfaces of the public child classes of a non-generic sealed type, and of an enum's parameterized cases.
- The macro fills it in for sealed types only under `Surface.methodsOf`, which RPC and `@Endpoint` routing use. That code binds each surface to a variable once. `Surface.of` repeats a type's code at every use, so a large hierarchy could exceed the JVM's method size limit.
- The log has the concrete class in `@type`, the same name that `Weaver` uses in JSON, followed by the fields.
- Case objects are logged by name.
- It still logs only the class name for private subtypes, generic hierarchies, and values typed as `Any`, because their secrets are unknown.

- A `@secret` on a trait member also covers the case class fields that implement it.
- Default arguments are evaluated on first use, so listing a subtype never runs its defaults.
- Classes nested in a class or trait are logged by name, because the generated code can't refer to them.

## Alternatives and Why Not?

- `toString`, as Airframe does: it prints `@secret` fields.
- Read the fields at runtime from `Product`: it does not know the annotations.
