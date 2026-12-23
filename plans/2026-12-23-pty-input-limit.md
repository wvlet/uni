# Limit the unread input of a PTY program

## Goals

- A program that doesn't read its input can't make `PosixPty` use memory without limit.

## Background

- `write` puts input in a queue and returns at once, because it can run on the thread that reads the program's output. The queue had no limit.

## Design

- Lane: Express, a small fix with a clear diagnosis.
- While 16 MiB of input are waiting, `write` throws an `IOException` and sends nothing. Uni's WebSocket senders have the same limit.
- One write may go over the limit, so a large paste is never refused by itself.
- A reply of the terminal that is refused is dropped with a warning, so the program's output still reaches the screen. User input that is refused fails.

## Alternatives and Why Not?

- Block until there is room: the thread that reads the output could wait forever.
- Drop the input and log a warning: the program would get broken input without the caller knowing.
