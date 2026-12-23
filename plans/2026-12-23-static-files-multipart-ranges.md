# Answer several byte ranges with multipart/byteranges

## Goals

- A client that asks `StaticFiles` for several parts of a file in one request gets only those parts.

## Background

- Several ranges got the whole file. RFC 9110 allows that, but it wastes the transfer of a large file.
- RFC 9110 also warns that many small or overlapping ranges can be an attack.

## Design

- Lane: Standard, pre-approved.
- Several ranges get one `206` response of type `multipart/byteranges`, with the parts in the order of the request.
- The body is built in memory, so it is limited: up to 16 ranges, without overlaps, and 1 MiB in total. Other requests get the whole file, streamed as before.
- Ranges past the end of the file are left out. If one range is left, it gets a normal single-range response. If none is left, the answer is 416.

## Alternatives and Why Not?

- Stream the parts from the file: it needs a new body type in each of the four servers, for requests that are rare and usually small.
- Merge overlapping ranges: a valid client has no reason to send them.
