# Keep a uni-harness reply that is cut off

## Goals

- After quitting, or closing the window, during a reply, the chat shows the part that arrived.

## Background

- The server stored a reply only once it was complete, and the chat got its title at the same time.
- Closing a window cancels its streams on the server, and saving a chat is synchronous.

## Design

Lane: Express, a fix with a clear diagnosis. The saved format stays the same.

- A reply that is cancelled or fails is stored as an ordinary message with the text so far.
- A reply is also saved at most once a second while it streams in, for a process that is killed.
- A chat gets its title with its first prompt, so a cut-off chat isn't left as "New chat".

## Alternatives and Why Not?

- **Mark the message as cut off:** needs a new field in the saved file and a new label in the UI.
