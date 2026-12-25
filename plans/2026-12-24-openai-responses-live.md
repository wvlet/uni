# Test OpenAIClient's Responses API against a live endpoint

## Goals

- Replies of current models survive decoding and encoding, so output items can go back unchanged in the next turn.
- Anyone with an endpoint and a key can check that again.

## Background

- Stateless use sends output items back as input. OpenAI's API reference asks callers to preserve `phase` of assistant messages, because dropping it can degrade answers.
- Running the client against a live endpoint showed that the types dropped `phase`, `logprobs`, cache-write token counts, and other fields.

## Design

Lane: Express. Fixes with a clear diagnosis, plus tests.

- `Item.Message` gets `phase`, and `ResponseUsage` gets `cacheWriteTokens`.
- Every other unmodeled field is kept in an `extra` map, as `ResponsesRequest` and `Response` already do.
- An `error` stream event with a nested `error` object keeps its message and code.
- `OpenAIResponsesLiveTest` skips unless `UNI_OPENAI_TEST_BASE_URL` is set. It compares each raw reply with its decoded and encoded form.

## Alternatives and Why Not?

- Keep the raw JSON next to each typed value: a changed copy would disagree with its raw JSON.
- Model every field: the API adds fields faster than Uni releases.
