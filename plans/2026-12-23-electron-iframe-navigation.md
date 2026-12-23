# Stop the RPC streams of an iframe when it navigates

## Goals

- When a permitted iframe of an Electron window goes to another page, the streams of its old page stop.

## Background

- Streams stopped only when the main frame navigated or the window closed. An iframe that navigated left its streams running with no reader.
- Electron reports the start of each navigation with the frame. A frame keeps its `frameTreeNodeId` when it navigates.

## Design

- Lane: Express. A fix with a clear cause.
- A stream remembers the ids of its frame and of the frames around it. A navigation of any of them cancels the stream, since it also removes the frames inside.
- Navigations within the same page don't cancel streams, as for the main frame.
- `ElectronTestbed` can simulate calls from an iframe and its navigation, so apps can test this too.

## Alternatives and Why Not?

- Match the process and routing ids: they change when a navigation moves the frame to another process.
