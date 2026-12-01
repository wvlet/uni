# Leave no file behind when the first OPFS write of it fails

## Goals

- `Opfs` keeps its promise: a failed write "leaves no file if there was none". Today it sometimes leaves an empty one, and `OpfsTest` fails on CI now and then because of it.

## Background

- Creating a file handle makes an empty file, so when a first write fails, Uni aborts the stream and removes the file. It ignores an error from that removal.
- In Chromium, the file's lock can outlive `abort()` briefly. `removeEntry` then fails with NoModificationAllowedError.
- Measured on CI (Linux, Chromium 131), 18,000 failed first writes: 126 left a file, and 126 removals failed with that error. No abort failed, and no write wrongly succeeded. With 8 busy loops on the runner the rate is 120 in 9,000; idle, 6 in 9,000.
- It didn't occur on macOS in 6,000 loops, idle and loaded.

## Design

Lane: Express by its content (a bug fix with a clear diagnosis), but gated because the user asked to see the fix first.

- User flow: a caller whose first write of a file fails, for example for lack of space, gets the same error as today, and `exists` then returns false. A retry with `CreateNew` works instead of failing with "already exists".
- Retry the removal while it fails with NoModificationAllowedError, with short growing delays, for about one second in total. Other errors aren't retried. The file's Uni lock is held meanwhile, so Uni's reads, `info`, and `exists` wait. Only `list`, which is documented to include files whose first write is in progress, can show it in between.
- If it still fails, the write's error stays the one reported, and the removal's error is added to it as suppressed instead of being dropped. The scaladoc says a file may then remain.
- Only this cleanup retries. `delete` still fails at once on a file that is open elsewhere, as documented.
- The test also checks that the second write failed, and covers the retry by making `removeEntry` fail a set number of times, so it doesn't depend on timing.
- Verify on CI with the same stress test before merging: 18,000 failed first writes must leave no file.

## Alternatives and Why Not?

- **Wait a fixed time after `abort()`.** Slows every failed write, and is still a guess under load.
- **Change only the test.** Hides a file that users would get.
- **Retry in `delete` too.** Delays the error for files that are really open, and no failure was seen there.
